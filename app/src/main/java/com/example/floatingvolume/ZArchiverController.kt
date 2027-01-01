package com.example.floatingvolume

import android.app.Activity
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.webkit.MimeTypeMap
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import com.example.floatingvolume.sketch.SketchMiniActivity

/**
 * Zero-dependency whole-device Files & Archive Manager controller for Storage Hub sub-tab 2.
 * Uses 3-tier symlink-normalized routing across Internal Storage (MANAGE_EXTERNAL_STORAGE),
 * DocumentsContract SAF, PureArchiveEngine, and DaemonTransportClient/LocalAdbEngine (UID 2000)
 * for Android/data, Android/obb, Android/media fallback, and read-only root (/) inspection.
 */
class ZArchiverController(
    private val activity: Activity,
    private val prefs: SharedPreferences,
    private val hostContainer: LinearLayout,
    private val isDarkThemeProvider: () -> Boolean,
    private val canonicalModelsDirProvider: () -> File?,
    private val onPickTreeUri: () -> Unit,
    private val onPickSingleFileUri: () -> Unit,
    private val onPickCreateArchiveUri: (mimeType: String, suggestedName: String) -> Unit,
    private val onInstallPackageUri: (uri: Uri, displayName: String) -> Unit,
    private val localAdbEngineProvider: () -> LocalAdbEngine? = { null },
    private val transportClientProvider: () -> DaemonTransportClient? = { null },
    private val onOpenAdbTab: () -> Unit = {},
    private val onOpenCacheCleaner: () -> Unit = onOpenAdbTab,
    private val onExitToPrimaryTab: () -> Unit = {}
) {

    enum class SourceMode {
        INTERNAL_STORAGE,
        APP_STORAGE,
        SAF_TREE,
        ADB_DATA,
        ADB_OBB,
        ADB_ROOT
    }

    enum class ClipboardOp {
        COPY,
        MOVE
    }

    private data class ClipboardEntry(
        val op: ClipboardOp,
        val items: List<BrowserItem>
    )

    enum class ViewMode {
        DETAILED,
        COMPACT,
        GRID
    }

    enum class SortField {
        NAME,
        SIZE,
        DATE,
        TYPE
    }

    data class FavoriteItem(
        val path: String,
        val label: String,
        val isDirectory: Boolean
    )

    data class SafBookmark(
        val treeUri: String,
        val label: String
    )

    data class BrowserItem(
        val id: String,
        val name: String,
        val isDirectory: Boolean,
        val sizeBytes: Long,
        val lastModifiedMs: Long,
        val mimeType: String,
        val localFile: File? = null,
        val documentUri: Uri? = null,
        val adbPath: String? = null,
        val isSymlink: Boolean = false,
        val isReadOnlyHeader: Boolean = false,
        val childCount: Int = -1
    )

    private data class NavFrame(
        val mode: SourceMode,
        val label: String,
        val localDir: File? = null,
        val treeUri: Uri? = null,
        val documentId: String? = null,
        val adbPath: String? = null
    )

    private data class PendingCompressRequest(
        val format: PureArchiveEngine.CreateFormat,
        val items: List<BrowserItem>,
        val encryptPassword: String? = null
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "FerriteFilesIo").apply { isDaemon = true }
    }
    private val activeDialogs = CopyOnWriteArrayList<Dialog>()
    private val dialogRepainters = mutableMapOf<Dialog, (Boolean) -> Unit>()
    private var screenshotProtectionEnabled: Boolean = false
    private var activeTextEditorSheet: TextLogEditorSheet? = null
    private var activeStorageAnalyzer: StorageSpaceAnalyzer? = null
    private val isDetached = AtomicBoolean(false)
    private val isBusy = AtomicBoolean(false)
    private val cancelOpFlag = AtomicBoolean(false)
    private val queuePauseFlag = AtomicBoolean(false)
    private val queueSkipFlag = AtomicBoolean(false)
    private val queueOverwriteAllFlag = AtomicBoolean(false)
    private var opStartedAtMs: Long = 0L

    private var isDark = true
    private var uiBuilt = false
    private var sourceMode: SourceMode = SourceMode.INTERNAL_STORAGE
    private var viewMode: ViewMode = ViewMode.DETAILED
    private var showHidden: Boolean = false
    private var sortField: SortField = SortField.NAME
    private var sortAscending: Boolean = true
    private var filesSettings: FilesSettingsConfig = FilesSettingsConfig()
    private val filesSettingsPrefs by lazy {
        activity.getSharedPreferences(FilesSettingsConfig.PREFS_NAME, Context.MODE_PRIVATE)
    }
    private var searchOpen: Boolean = false
    private var searchQuery: String = ""
    private var multiSelectMode: Boolean = false
    private var currentFrame: NavFrame? = null
    private val backStack = mutableListOf<NavFrame>()
    private var currentItems: List<BrowserItem> = emptyList()
    private val selectedIds = LinkedHashSet<String>()
    private var lastLoadedStatus: String = "Ready"
    private var pendingCompress: PendingCompressRequest? = null
    private var pendingSafExtractArchive: BrowserItem? = null
    private var pendingSafCopyOutItem: BrowserItem? = null
    private var pendingAdbImportDestDir: String? = null
    private var lastAdbGateMessage: String? = null
    private var lastAllFilesGateMessage: String? = null
    private var lastSelinuxDeniedMessage: String? = null
    private var lastTraversalNotice: String? = null
    private var clipboardEntry: ClipboardEntry? = null
    private var lastLoadedViaAdb: Boolean = false

    // UI references
    private val themedCards = mutableListOf<View>()
    private val themedSubCards = mutableListOf<View>()
    private val themedPrimaryTexts = mutableListOf<TextView>()
    private val themedMutedTexts = mutableListOf<TextView>()
    private val themedSecondaryButtons = mutableListOf<Button>()

    private lateinit var headerBar: LinearLayout
    private lateinit var normalHeaderRow: LinearLayout
    private lateinit var searchHeaderRow: LinearLayout
    private lateinit var btnHeaderBack: Button
    private lateinit var headerTitleBtn: LinearLayout
    private lateinit var tvHeaderTitle: TextView
    private lateinit var tvHeaderParent: TextView
    private lateinit var btnHeaderSearch: Button
    private lateinit var btnHeaderViewSort: ImageButton
    private lateinit var btnHeaderSettings: ImageButton
    private lateinit var btnHeaderMore: Button
    private lateinit var btnSearchClose: Button
    private lateinit var etSearchQuery: EditText
    private lateinit var btnSearchClear: Button
    private lateinit var tvStatusBanner: TextView
    private lateinit var progressContainer: LinearLayout
    private lateinit var progressBar: ProgressBar
    private lateinit var tvProgressText: TextView
    private lateinit var btnCancelProgress: Button
    private lateinit var btnPauseProgress: Button
    private lateinit var btnSkipProgress: Button
    private lateinit var btnOverwriteAllProgress: Button
    private lateinit var multiSelectBar: LinearLayout
    private lateinit var btnSelectAll: Button
    private lateinit var btnCompressSelected: Button
    private lateinit var btnCopySelected: Button
    private lateinit var btnCutSelected: Button
    private lateinit var btnDeleteSelected: Button
    private lateinit var btnDoneSelect: Button
    private lateinit var clipboardBar: LinearLayout
    private lateinit var tvClipboardLabel: TextView
    private lateinit var btnClipboardPaste: Button
    private lateinit var btnClipboardCancel: Button
    private lateinit var listContainer: LinearLayout
    private lateinit var fabCreate: Button

    fun attach() {
        isDetached.set(false)
        isDark = isDarkThemeProvider()
        loadViewSortPrefs()
        cleanupAdbStageDir()
        if (!uiBuilt) {
            buildUi()
            uiBuilt = true
        }
        applyTheme(isDark)
        if (AppLockManager.isDuressSessionActive()) {
            currentItems = emptyList()
            selectedIds.clear()
            return
        }
        if (currentFrame == null) {
            val startRoot = FilesSettingsConfig.sanitizeFolderPath(filesSettings.homeFolder) ?: LocalAdbEngine.INTERNAL_STORAGE_ROOT
            openInternalStorageRoot(startRoot, formatRootDisplayLabel(startRoot))
        } else {
            refreshCurrentDirectory()
        }
    }

    fun refresh() {
        if (!uiBuilt || isDetached.get()) return
        if (AppLockManager.isDuressSessionActive()) {
            currentItems = emptyList()
            selectedIds.clear()
            return
        }
        val grantedNow = sourceMode == SourceMode.INTERNAL_STORAGE &&
            lastAllFilesGateMessage != null &&
            (hasAllFilesAccess() || isAdbConnected())
        if (isCurrentAdbMode() || grantedNow || (currentFrame?.mode == SourceMode.INTERNAL_STORAGE && lastLoadedViaAdb != isAdbConnected() && !hasAllFilesAccess())) {
            refreshCurrentDirectory()
        } else {
            updateActionStates()
        }
    }

    fun isImportableAiModelFile(fileName: String): Boolean {
        val lower = fileName.lowercase(java.util.Locale.US)
        return lower.endsWith(".gguf") || lower.endsWith(".litertlm")
    }

    fun registerFileToLibrary(file: File, isRagIndexed: Boolean = false, chunkCount: Int = 0): Boolean {
        if (AppLockManager.isDuressSessionActive() || !file.exists() || !file.isFile) return false
        val lower = file.name.lowercase(java.util.Locale.US)
        val (cat, mime) = when {
            lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".webp") ->
                Pair(LibraryCategory.IMAGES, "image/*")
            lower.endsWith(".mp4") || lower.endsWith(".gif") || lower.endsWith(".webm") ->
                Pair(LibraryCategory.VIDEO, "video/*")
            lower.endsWith(".mp3") || lower.endsWith(".wav") || lower.endsWith(".m4a") || lower.endsWith(".ogg") ->
                Pair(LibraryCategory.AUDIO, "audio/*")
            else -> Pair(LibraryCategory.DOCS, "application/octet-stream")
        }
        return AsmModelOrchestrator.getInstance(activity).libraryStore.registerOrUpdate(
            LibraryEntry(
                id = file.name,
                canonicalPathOrUri = file.absolutePath,
                title = file.name,
                category = cat,
                sourceModule = "zarchiver",
                mimeType = mime,
                sizeBytes = file.length(),
                createdAtMs = System.currentTimeMillis(),
                ragIndexed = isRagIndexed,
                ragChunkCount = chunkCount,
                tags = listOf("zarchiver")
            )
        )
    }

    fun hasOpenUtilitySheet(): Boolean =
        activeTextEditorSheet?.isShowing() == true || activeStorageAnalyzer?.isShowing() == true

    fun dismissOpenUtilitySheet(): Boolean {
        if (activeTextEditorSheet?.isShowing() == true) {
            activeTextEditorSheet?.dismiss()
            return true
        }
        if (activeStorageAnalyzer?.isShowing() == true) {
            activeStorageAnalyzer?.dismiss()
            return true
        }
        return false
    }

    fun hasBackStackOrSelection(): Boolean {
        if (!uiBuilt || isDetached.get()) return false
        return searchOpen || multiSelectMode || selectedIds.isNotEmpty() || canNavigateUp()
    }

    fun handleBackPress(): Boolean {
        if (!uiBuilt || isDetached.get()) return false
        if (dismissOpenUtilitySheet()) return true
        if (searchOpen) {
            closeInlineSearch()
            return true
        }
        if (multiSelectMode || selectedIds.isNotEmpty()) {
            exitMultiSelect()
            return true
        }
        if (canNavigateUp()) {
            navigateUp()
            return true
        }
        return false
    }

    fun applyTheme(dark: Boolean) {
        isDark = dark
        if (!uiBuilt) return

        val bg = if (dark) "#000000" else "#F8FAFC"
        val cardBg = if (dark) "#0E0E12" else "#FFFFFF"
        val cardStroke = if (dark) "#1E1E26" else "#E2E8F0"
        val subBg = if (dark) "#16161D" else "#F1F5F9"
        val subStroke = if (dark) "#23232E" else "#CBD5E1"
        val textPrimary = Color.parseColor(if (dark) "#F2F2F5" else "#0F172A")
        val textMuted = Color.parseColor(if (dark) "#8A8A98" else "#475569")

        hostContainer.setBackgroundColor(Color.parseColor(bg))
        val accentBg = if (dark) filesSettings.headerAccent.darkHex else filesSettings.headerAccent.lightHex
        headerBar.background = makeRoundedBg(accentBg, cardStroke, 12f)
        headerBar.setPadding(dp(2), dp(2), dp(2), dp(2))

        themedCards.forEach { v ->
            val pL = v.paddingLeft; val pT = v.paddingTop; val pR = v.paddingRight; val pB = v.paddingBottom
            v.background = makeRoundedBg(cardBg, cardStroke, 12f)
            v.setPadding(pL, pT, pR, pB)
        }
        themedSubCards.forEach { v ->
            val pL = v.paddingLeft; val pT = v.paddingTop; val pR = v.paddingRight; val pB = v.paddingBottom
            v.background = makeRoundedBg(subBg, subStroke, 10f)
            v.setPadding(pL, pT, pR, pB)
        }
        themedPrimaryTexts.forEach { it.setTextColor(textPrimary) }
        themedMutedTexts.forEach { it.setTextColor(textMuted) }
        themedSecondaryButtons.forEach { b ->
            b.background = makeRoundedBg(
                if (dark) "#16161D" else "#F1F5F9",
                if (dark) "#262D40" else "#CBD5E1",
                10f
            )
            b.setTextColor(textPrimary)
        }

        listOf(btnHeaderBack, btnHeaderSearch, btnHeaderMore, btnSearchClose, btnSearchClear).forEach { b ->
            b.background = ColorDrawable(Color.TRANSPARENT)
            b.setTextColor(textPrimary)
        }
        btnHeaderViewSort.background = ColorDrawable(Color.TRANSPARENT)
        btnHeaderViewSort.imageTintList = ColorStateList.valueOf(textPrimary)
        btnHeaderSettings.background = ColorDrawable(Color.TRANSPARENT)
        btnHeaderSettings.setImageDrawable(makeGearIconDrawable(textPrimary))
        etSearchQuery.setTextColor(textPrimary)
        etSearchQuery.setHintTextColor(textMuted)
        btnCancelProgress.background = makeRoundedBg("#991B1B", "#EF4444", 10f)
        btnCancelProgress.setTextColor(Color.WHITE)
        listOf(btnPauseProgress, btnSkipProgress, btnOverwriteAllProgress).forEach { b ->
            b.background = makeRoundedBg(if (dark) "#16161D" else "#F1F5F9", if (dark) "#262D40" else "#CBD5E1", 10f)
            b.setTextColor(textPrimary)
        }
        btnClipboardPaste.background = makeRoundedBg("#0D9488", "#14B8A6", 10f)
        btnClipboardPaste.setTextColor(Color.WHITE)
        btnClipboardCancel.background = makeRoundedBg(if (dark) "#1E222E" else "#E2E8F0", if (dark) "#334155" else "#CBD5E1", 10f)
        btnClipboardCancel.setTextColor(textPrimary)

        val hasSel = selectedIds.isNotEmpty()
        btnCompressSelected.background = makeRoundedBg(
            if (hasSel) "#2563EB" else if (dark) "#16161D" else "#E2E8F0",
            if (hasSel) "#3B82F6" else if (dark) "#262D40" else "#CBD5E1",
            10f
        )
        btnCompressSelected.setTextColor(if (hasSel) Color.WHITE else textMuted)
        btnCopySelected.background = makeRoundedBg(if (dark) "#16161D" else "#F1F5F9", if (dark) "#262D40" else "#CBD5E1", 10f)
        btnCopySelected.setTextColor(if (hasSel) textPrimary else textMuted)
        btnCutSelected.background = makeRoundedBg(if (dark) "#16161D" else "#F1F5F9", if (dark) "#262D40" else "#CBD5E1", 10f)
        btnCutSelected.setTextColor(if (hasSel) textPrimary else textMuted)
        btnDeleteSelected.background = makeRoundedBg(
            if (hasSel) "#991B1B" else if (dark) "#1E1618" else "#FEE2E2",
            if (hasSel) "#EF4444" else if (dark) "#3A2226" else "#FCA5A5",
            10f
        )
        btnDeleteSelected.setTextColor(
            if (hasSel) Color.WHITE else Color.parseColor(if (dark) "#FCA5A5" else "#991B1B")
        )
        fabCreate.background = makeRoundedBg(
            if (dark) "#2563EB" else "#1D4ED8",
            if (dark) "#60A5FA" else "#2563EB",
            28f
        )
        fabCreate.setTextColor(Color.WHITE)

        updateHeaderText()
        renderClipboardBar()
        renderFileRows()
        activeTextEditorSheet?.applyTheme(dark)
        activeStorageAnalyzer?.applyTheme(dark)
        dialogRepainters.values.toList().forEach { painter ->
            runCatching { painter(dark) }
        }
    }

    fun setScreenshotProtection(enabled: Boolean) {
        screenshotProtectionEnabled = enabled
        activeDialogs.toList().forEach { applyDialogWindowSecurity(it) }
        activeTextEditorSheet?.setScreenshotProtection(enabled)
        activeStorageAnalyzer?.setScreenshotProtection(enabled)
    }

    private fun isActivitySafe(): Boolean =
        !isDetached.get() && !activity.isFinishing && !activity.isDestroyed

    private fun applyDialogWindowSecurity(d: Dialog) {
        val win = d.window ?: return
        if (screenshotProtectionEnabled) {
            win.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            win.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    fun isPointInsideInteractiveHorizontal(rawX: Int, rawY: Int): Boolean = false

    fun handleTreeUriSelected(treeUri: Uri) {
        if (isDetached.get()) return
        try {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            activity.contentResolver.takePersistableUriPermission(treeUri, flags)
        } catch (_: Throwable) {
            try {
                activity.contentResolver.takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Throwable) {
                Toast.makeText(activity, "Folder opened for this session (provider declined persistent access)", Toast.LENGTH_LONG).show()
            }
        }

        val pendingCopyOut = pendingSafCopyOutItem
        if (pendingCopyOut != null) {
            pendingSafCopyOutItem = null
            val rootDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            if (rootDocId != null) {
                startCopyOutAdbToSaf(pendingCopyOut, treeUri, rootDocId)
                return
            }
        }

        val pendingExtract = pendingSafExtractArchive
        if (pendingExtract != null) {
            pendingSafExtractArchive = null
            val rootDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            if (rootDocId != null) {
                startExtractToSafTree(pendingExtract, treeUri, rootDocId)
                return
            }
        }

        val label = resolveTreeLabel(treeUri)
        saveSafBookmark(SafBookmark(treeUri = treeUri.toString(), label = label))
        renderSafBookmarkChips()
        openSafTreeRoot(treeUri, label)
    }

    fun handleSingleFileUriSelected(uri: Uri) {
        if (isDetached.get()) return
        val info = querySingleDocumentMeta(uri)
        val pendingAdbDir = pendingAdbImportDestDir
        if (pendingAdbDir != null) {
            pendingAdbImportDestDir = null
            if (!PureArchiveEngine.validatePathSegment(info.first)) {
                Toast.makeText(activity, "Invalid filename for ADB copy-in", Toast.LENGTH_SHORT).show()
                return
            }
            val destPath = "$pendingAdbDir/${info.first}"
            startCopyInStreamToAdb(info.first, info.second, destPath) {
                activity.contentResolver.openInputStream(uri)
                    ?: throw IOException("Could not open selected document URI")
            }
            return
        }

        val item = BrowserItem(
            id = "doc:${uri}",
            name = info.first,
            isDirectory = false,
            sizeBytes = info.second,
            lastModifiedMs = info.third,
            mimeType = guessMimeType(info.first, activity.contentResolver.getType(uri)),
            documentUri = uri
        )
        if (PureArchiveEngine.isInstallablePackageName(item.name)) {
            onInstallPackageUri(uri, item.name)
            return
        }
        showItemActionsDialog(item)
    }

    fun handleCreateArchiveUriResult(uri: Uri?) {
        val req = pendingCompress
        pendingCompress = null
        if (req == null) return
        if (uri == null) {
            setStatus("Compression canceled.")
            return
        }
        runCompressOperation(req.items, req.format, outputUri = uri, outputFile = null, encryptPassword = req.encryptPassword)
    }

    fun detach() {
        isDetached.set(true)
        cancelOpFlag.set(true)
        queuePauseFlag.set(false)
        ArchiveInspectorSheet.clearSessionPasswords()
        pendingCompress = null
        pendingSafExtractArchive = null
        pendingSafCopyOutItem = null
        pendingAdbImportDestDir = null
        clearKeepScreenOn()
        activeDialogs.forEach { d -> runCatching { if (d.isShowing) d.dismiss() } }
        activeDialogs.clear()
        dialogRepainters.clear()
        activeTextEditorSheet = null
        activeStorageAnalyzer = null
        cleanupAdbStageDir()
        cleanupParallelStageDir()
        FilesThumbnailLoader.cancelPending()
        runCatching { ioExecutor.shutdownNow() }
    }

    private fun buildUi() {
        hostContainer.removeAllViews()
        themedCards.clear()
        themedSubCards.clear()
        themedPrimaryTexts.clear()
        themedMutedTexts.clear()
        themedSecondaryButtons.clear()

        // 360dp-safe single-line minimal header bar (0dp inter-button gaps, 48dp touch targets)
        headerBar = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        hostContainer.addView(headerBar, matchWrap(bottom = dp(6)))

        normalHeaderRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun iconBtn(glyph: String, contentDesc: String, onClick: () -> Unit): Button = Button(activity).apply {
            isAllCaps = false
            text = glyph
            contentDescription = contentDesc
            minWidth = dp(48)
            minHeight = dp(48)
            setPadding(0, 0, 0, 0)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTypeface(null, Typeface.BOLD)
            background = ColorDrawable(Color.TRANSPARENT)
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            setOnClickListener { onClick() }
        }
        btnHeaderBack = iconBtn("←", "Navigate up") {
            if (!handleBackPress()) onExitToPrimaryTab()
        }
        headerTitleBtn = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPadding(dp(4), dp(2), dp(4), dp(2))
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { showQuickJumpSheet() }
        }
        tvHeaderTitle = TextView(activity).apply {
            text = "Internal Storage"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(null, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        tvHeaderParent = TextView(activity).apply {
            text = "Storage ▾"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        themedPrimaryTexts.add(tvHeaderTitle)
        themedMutedTexts.add(tvHeaderParent)
        headerTitleBtn.addView(tvHeaderTitle)
        headerTitleBtn.addView(tvHeaderParent)

        btnHeaderSearch = iconBtn("⌕", "Search current folder") { openInlineSearch() }
        btnHeaderViewSort = ImageButton(activity).apply {
            setImageResource(R.drawable.ic_view_sort)
            contentDescription = "View and sort"
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = ColorDrawable(Color.TRANSPARENT)
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            setOnClickListener { showViewSortSheet() }
        }
        btnHeaderSettings = ImageButton(activity).apply {
            contentDescription = "Files Settings"
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = ColorDrawable(Color.TRANSPARENT)
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(48))
            setOnClickListener { showFilesSettingsSheet() }
        }
        btnHeaderMore = iconBtn("⋮", "More options") { showOverflowMenu() }

        normalHeaderRow.addView(btnHeaderBack)
        normalHeaderRow.addView(headerTitleBtn)
        normalHeaderRow.addView(btnHeaderSearch)
        normalHeaderRow.addView(btnHeaderViewSort)
        normalHeaderRow.addView(btnHeaderSettings)
        normalHeaderRow.addView(btnHeaderMore)
        headerBar.addView(normalHeaderRow, matchWrap())

        // Inline search header row (toggled via Search icon)
        searchHeaderRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        btnSearchClose = iconBtn("←", "Close search") { closeInlineSearch() }
        etSearchQuery = EditText(activity).apply {
            hint = "Filter folder…"
            isSingleLine = true
            minHeight = dp(48)
            background = ColorDrawable(Color.TRANSPARENT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(4), 0, dp(4), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    searchQuery = s?.toString().orEmpty()
                    renderFileRows()
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }
        btnSearchClear = iconBtn("✕", "Clear search") {
            etSearchQuery.setText("")
        }
        searchHeaderRow.addView(btnSearchClose)
        searchHeaderRow.addView(etSearchQuery)
        searchHeaderRow.addView(btnSearchClear)
        headerBar.addView(searchHeaderRow, matchWrap())

        // Compact single-line status readout
        tvStatusBanner = TextView(activity).apply {
            text = lastLoadedStatus
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(6), dp(2), dp(6), dp(4))
        }
        themedMutedTexts.add(tvStatusBanner)
        hostContainer.addView(tvStatusBanner)

        // Progress container (shown during active file/archive/ADB stage I/O)
        progressContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        themedSubCards.add(progressContainer)
        progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
        }
        progressContainer.addView(progressBar, matchWrap(bottom = dp(6)))
        val progRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tvProgressText = TextView(activity).apply {
            text = "Working…"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        themedPrimaryTexts.add(tvProgressText)
        btnCancelProgress = Button(activity).apply {
            isAllCaps = false
            text = "Cancel"
            minWidth = dp(72)
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener {
                cancelOpFlag.set(true)
                tvProgressText.text = "Canceling…"
            }
        }
        progRow.addView(tvProgressText)
        progRow.addView(btnCancelProgress)
        progressContainer.addView(progRow, matchWrap(bottom = dp(6)))

        val queueCtrlRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun makeQueueBtn(label: String, onClick: () -> Unit): Button = Button(activity).apply {
            isAllCaps = false
            text = label
            minWidth = 0
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
            setOnClickListener { onClick() }
        }
        btnPauseProgress = makeQueueBtn("Pause") {
            val paused = !queuePauseFlag.get()
            queuePauseFlag.set(paused)
            btnPauseProgress.text = if (paused) "Resume" else "Pause"
            tvProgressText.text = if (paused) "Paused — tap Resume or Cancel" else "Resuming…"
        }
        btnSkipProgress = makeQueueBtn("Skip") {
            queueSkipFlag.set(true)
            tvProgressText.text = "Skipping current item…"
        }
        btnOverwriteAllProgress = makeQueueBtn("Overwrite All") {
            queueOverwriteAllFlag.set(true)
            btnOverwriteAllProgress.text = "Overwrite ✓"
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = 0
        }
        queueCtrlRow.addView(btnPauseProgress)
        queueCtrlRow.addView(btnSkipProgress)
        queueCtrlRow.addView(btnOverwriteAllProgress)
        progressContainer.addView(queueCtrlRow, matchWrap())
        hostContainer.addView(progressContainer, matchWrap(bottom = dp(6)))

        // Multi-select contextual action bar
        multiSelectBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        themedSubCards.add(multiSelectBar)
        fun compactBarBtn(label: String, onClick: () -> Unit): Button = Button(activity).apply {
            isAllCaps = false
            text = label
            minWidth = 0
            minHeight = dp(48)
            setPadding(dp(6), 0, dp(6), 0)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) }
            setOnClickListener { onClick() }
        }
        btnSelectAll = compactBarBtn("All") { toggleSelectAll() }.also { themedSecondaryButtons.add(it) }
        btnCompressSelected = compactBarBtn("Zip") { openCompressDialog() }
        btnCopySelected = compactBarBtn("Copy") {
            val sel = currentItems.filter { selectedIds.contains(it.id) && !it.isSymlink }
            if (sel.isNotEmpty()) { setClipboard(ClipboardOp.COPY, sel); exitMultiSelect() }
        }
        btnCutSelected = compactBarBtn("Cut") {
            val sel = currentItems.filter { selectedIds.contains(it.id) && !it.isSymlink }
            if (sel.isNotEmpty()) { setClipboard(ClipboardOp.MOVE, sel); exitMultiSelect() }
        }
        btnDeleteSelected = compactBarBtn("Del") { confirmDeleteSelected() }
        btnDoneSelect = compactBarBtn("Done") { exitMultiSelect() }.also {
            (it.layoutParams as LinearLayout.LayoutParams).marginEnd = 0
            themedSecondaryButtons.add(it)
        }
        multiSelectBar.addView(btnSelectAll)
        multiSelectBar.addView(btnCompressSelected)
        multiSelectBar.addView(btnCopySelected)
        multiSelectBar.addView(btnCutSelected)
        multiSelectBar.addView(btnDeleteSelected)
        multiSelectBar.addView(btnDoneSelect)
        hostContainer.addView(multiSelectBar, matchWrap(bottom = dp(6)))

        // Sticky cross-storage Copy/Cut clipboard bar
        clipboardBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(10), dp(6), dp(8), dp(6))
        }
        themedSubCards.add(clipboardBar)
        tvClipboardLabel = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) }
        }
        themedPrimaryTexts.add(tvClipboardLabel)
        btnClipboardPaste = Button(activity).apply {
            isAllCaps = false
            text = "Paste"
            minWidth = dp(68)
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { pasteClipboardHere() }
        }
        btnClipboardCancel = Button(activity).apply {
            isAllCaps = false
            text = "Cancel"
            minWidth = dp(64)
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { clearClipboard() }
        }
        clipboardBar.addView(tvClipboardLabel)
        clipboardBar.addView(btnClipboardPaste, wrapWithEnd(dp(6)))
        clipboardBar.addView(btnClipboardCancel)
        hostContainer.addView(clipboardBar, matchWrap(bottom = dp(6)))

        // File list + floating '+' create button
        val listWrap = FrameLayout(activity)
        listContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(72))
        }
        listWrap.addView(
            listContainer,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        fabCreate = Button(activity).apply {
            isAllCaps = false
            text = "+"
            contentDescription = "Create folder, file, or archive"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            setTypeface(null, Typeface.NORMAL)
            setPadding(0, 0, 0, 0)
            elevation = dp(6).toFloat()
            layoutParams = FrameLayout.LayoutParams(dp(56), dp(56), Gravity.END or Gravity.BOTTOM).apply {
                bottomMargin = dp(8)
                marginEnd = dp(4)
            }
            setOnClickListener { showCreateMenuSheet() }
        }
        listWrap.addView(fabCreate)
        hostContainer.addView(listWrap, matchWrap())
    }

    private fun openInlineSearch() {
        searchOpen = true
        normalHeaderRow.visibility = View.GONE
        searchHeaderRow.visibility = View.VISIBLE
        etSearchQuery.requestFocus()
    }

    private fun closeInlineSearch() {
        searchOpen = false
        searchQuery = ""
        etSearchQuery.setText("")
        searchHeaderRow.visibility = View.GONE
        normalHeaderRow.visibility = View.VISIBLE
        renderFileRows()
    }

    private fun exitMultiSelect() {
        multiSelectMode = false
        selectedIds.clear()
        multiSelectBar.visibility = View.GONE
        renderFileRows()
        updateActionStates()
    }

    private fun openAppStorageRoot() {
        sourceMode = SourceMode.APP_STORAGE
        lastAdbGateMessage = null
        lastAllFilesGateMessage = null
        lastSelinuxDeniedMessage = null
        lastTraversalNotice = null
        lastLoadedViaAdb = false
        backStack.clear()
        selectedIds.clear()
        val workspace = getWorkspaceDir()
        currentFrame = NavFrame(mode = SourceMode.APP_STORAGE, label = "App Storage", localDir = null)
        val modelsDir = runCatching { canonicalModelsDirProvider() }.getOrNull()?.takeIf { it.exists() && it.isDirectory }
        val entries = mutableListOf<BrowserItem>()
        entries.add(
            BrowserItem(
                id = "root:workspace",
                name = "Workspace",
                isDirectory = true,
                sizeBytes = 0L,
                lastModifiedMs = workspace.lastModified(),
                mimeType = "inode/directory",
                localFile = workspace,
                childCount = workspace.listFiles()?.size ?: -1
            )
        )
        if (modelsDir != null) {
            entries.add(
                BrowserItem(
                    id = "root:models",
                    name = "Downloaded Models",
                    isDirectory = true,
                    sizeBytes = 0L,
                    lastModifiedMs = modelsDir.lastModified(),
                    mimeType = "inode/directory",
                    localFile = modelsDir,
                    childCount = modelsDir.listFiles()?.size ?: -1
                )
            )
        }
        currentItems = entries
        updateHeaderText()
        setStatus("${entries.size} app storage root(s) ready")
        applyTheme(isDark)
        updateActionStates()
    }

    private fun openInternalStorageRoot(rawRoot: String, label: String) {
        val norm = LocalAdbEngine.normalizeStoragePath(rawRoot) ?: LocalAdbEngine.INTERNAL_STORAGE_ROOT
        val hasAll = hasAllFilesAccess()
        val needsAdb = !hasAll || LocalAdbEngine.shouldHandoffToAdb(norm, hasAllFilesAccess = hasAll) ||
            (LocalAdbEngine.classifyPathTier(norm, hasAllFilesAccess = hasAll) == LocalAdbEngine.PathTier.ROOT_READ_ONLY)
        val targetMode = when {
            needsAdb && isAdbConnected() -> SourceMode.ADB_ROOT
            norm == LocalAdbEngine.ANDROID_DATA_ROOT || norm.startsWith("${LocalAdbEngine.ANDROID_DATA_ROOT}/") -> SourceMode.ADB_DATA
            norm == LocalAdbEngine.ANDROID_OBB_ROOT || norm.startsWith("${LocalAdbEngine.ANDROID_OBB_ROOT}/") -> SourceMode.ADB_OBB
            LocalAdbEngine.classifyPathTier(norm, hasAllFilesAccess = hasAll) == LocalAdbEngine.PathTier.ROOT_READ_ONLY -> SourceMode.ADB_ROOT
            else -> SourceMode.INTERNAL_STORAGE
        }
        sourceMode = targetMode
        lastAdbGateMessage = null
        lastAllFilesGateMessage = null
        lastSelinuxDeniedMessage = null
        lastTraversalNotice = null
        backStack.clear()
        selectedIds.clear()
        val resolvedLabel = formatRootDisplayLabel(norm)
        currentFrame = if (targetMode == SourceMode.INTERNAL_STORAGE) {
            NavFrame(mode = targetMode, label = resolvedLabel, localDir = File(norm))
        } else {
            NavFrame(mode = targetMode, label = resolvedLabel, adbPath = norm)
        }
        refreshCurrentDirectory()
    }

    private fun openAnyPath(rawPath: String, pushToBackStack: Boolean = false) {
        val norm = LocalAdbEngine.normalizeStoragePath(rawPath) ?: LocalAdbEngine.INTERNAL_STORAGE_ROOT
        val hasAll = hasAllFilesAccess()
        val tier = LocalAdbEngine.classifyPathTier(norm, hasAllFilesAccess = hasAll)
        val useAdb = when {
            tier == LocalAdbEngine.PathTier.ROOT_READ_ONLY -> true
            tier == LocalAdbEngine.PathTier.ADB_WRITABLE -> true
            !hasAll && isAdbConnected() -> true
            else -> false
        }
        val nextMode = if (useAdb) SourceMode.ADB_ROOT else SourceMode.INTERNAL_STORAGE
        if (pushToBackStack) {
            currentFrame?.let { backStack.add(it) }
        }
        sourceMode = nextMode
        lastAdbGateMessage = null
        lastAllFilesGateMessage = null
        lastSelinuxDeniedMessage = null
        lastTraversalNotice = null
        selectedIds.clear()
        val label = formatRootDisplayLabel(norm)
        currentFrame = if (useAdb) {
            NavFrame(mode = nextMode, label = label, adbPath = norm)
        } else {
            NavFrame(mode = nextMode, label = label, localDir = File(norm))
        }
        refreshCurrentDirectory()
    }

    private fun hasAllFilesAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }
    }

    private fun openAllFilesAccessSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            refreshCurrentDirectory()
            return
        }
        val appIntent = Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:${activity.packageName}")
        )
        val launched = try {
            activity.startActivity(appIntent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
        if (!launched) {
            try {
                activity.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            } catch (_: Throwable) {
                Toast.makeText(
                    activity,
                    "Open Android Settings → Apps → Special app access → All files access",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun openAdbRoot(mode: SourceMode) {
        val rootPath = when (mode) {
            SourceMode.ADB_DATA -> LocalAdbEngine.ANDROID_DATA_ROOT
            SourceMode.ADB_OBB -> LocalAdbEngine.ANDROID_OBB_ROOT
            else -> LocalAdbEngine.DEVICE_ROOT
        }
        openAnyPath(rootPath, pushToBackStack = false)
    }

    private fun openSafTreeRoot(treeUri: Uri, label: String) {
        val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
        if (docId == null) {
            Toast.makeText(activity, "Invalid SAF folder URI", Toast.LENGTH_SHORT).show()
            return
        }
        sourceMode = SourceMode.SAF_TREE
        lastAdbGateMessage = null
        lastAllFilesGateMessage = null
        lastSelinuxDeniedMessage = null
        lastTraversalNotice = null
        lastLoadedViaAdb = false
        backStack.clear()
        selectedIds.clear()
        currentFrame = NavFrame(mode = SourceMode.SAF_TREE, label = label, treeUri = treeUri, documentId = docId)
        refreshCurrentDirectory()
    }

    private fun navigateInto(item: BrowserItem) {
        val frame = currentFrame ?: return
        if (item.isSymlink) {
            if (item.adbPath != null && isAdbConnected()) {
                probeAndNavigateSymlink(item.adbPath, item.name)
            } else {
                Toast.makeText(activity, "Symlink is read-only", Toast.LENGTH_SHORT).show()
            }
            return
        }
        when {
            frame.mode == SourceMode.INTERNAL_STORAGE && item.localFile != null && item.isDirectory -> {
                val childNorm = LocalAdbEngine.normalizeStoragePath(item.localFile.absolutePath)
                if (childNorm != null) {
                    openAnyPath(childNorm, pushToBackStack = true)
                    return
                }
                backStack.add(frame)
                selectedIds.clear()
                currentFrame = NavFrame(mode = SourceMode.INTERNAL_STORAGE, label = item.name, localDir = item.localFile)
                refreshCurrentDirectory()
            }
            frame.mode == SourceMode.APP_STORAGE && item.localFile != null && item.isDirectory -> {
                backStack.add(frame)
                selectedIds.clear()
                currentFrame = NavFrame(mode = SourceMode.APP_STORAGE, label = item.localFile.name, localDir = item.localFile)
                refreshCurrentDirectory()
            }
            frame.mode == SourceMode.SAF_TREE && frame.treeUri != null && item.documentUri != null && item.isDirectory -> {
                val childDocId = runCatching { DocumentsContract.getDocumentId(item.documentUri) }.getOrNull() ?: return
                backStack.add(frame)
                selectedIds.clear()
                currentFrame = NavFrame(mode = SourceMode.SAF_TREE, label = item.name, treeUri = frame.treeUri, documentId = childDocId)
                refreshCurrentDirectory()
            }
            isCurrentAdbMode() && item.adbPath != null && item.isDirectory -> {
                val safePath = LocalAdbEngine.normalizeStoragePath(item.adbPath)
                if (safePath == null) {
                    Toast.makeText(activity, "Blocked invalid or unsafe directory path", Toast.LENGTH_SHORT).show()
                    return
                }
                openAnyPath(safePath, pushToBackStack = true)
            }
        }
    }

    private fun probeAndNavigateSymlink(rawSymlinkPath: String, displayName: String) {
        val safePath = LocalAdbEngine.normalizeStoragePath(rawSymlinkPath) ?: return
        val engine = transportClientProvider() ?: return
        setStatus("Checking symlink $displayName…")
        ioExecutor.execute {
            val res = engine.exec("[ -d ${LocalAdbEngine.shellSingleQuote(safePath)} ] && echo DIR", timeoutMs = 8_000L)
            val isDirTarget = res.stdout.lines().any { it.trim() == "DIR" }
            mainHandler.post {
                if (isDetached.get()) return@post
                if (isDirTarget) {
                    openAnyPath(safePath, pushToBackStack = true)
                } else {
                    Toast.makeText(activity, "File symlink is read-only", Toast.LENGTH_SHORT).show()
                    setStatus(lastLoadedStatus)
                }
            }
        }
    }

    private fun canNavigateUp(): Boolean {
        val frame = currentFrame ?: return false
        if (frame.mode == SourceMode.SAF_TREE) return backStack.isNotEmpty()
        if (frame.mode == SourceMode.APP_STORAGE) return frame.localDir != null
        val path = getCurrentDirectoryPath() ?: return backStack.isNotEmpty()
        return path != "/"
    }

    private fun navigateUp() {
        val frame = currentFrame ?: return
        if (frame.mode == SourceMode.SAF_TREE) {
            if (backStack.isEmpty()) {
                openInternalStorageRoot(LocalAdbEngine.INTERNAL_STORAGE_ROOT, "Internal Storage")
                return
            }
            val prev = backStack.removeAt(backStack.lastIndex)
            selectedIds.clear()
            currentFrame = prev
            sourceMode = prev.mode
            refreshCurrentDirectory()
            return
        }
        if (frame.mode == SourceMode.APP_STORAGE) {
            if (backStack.isEmpty()) {
                openAppStorageRoot()
            } else {
                val prev = backStack.removeAt(backStack.lastIndex)
                selectedIds.clear()
                currentFrame = prev
                sourceMode = prev.mode
                if (prev.mode == SourceMode.APP_STORAGE && prev.localDir == null) {
                    openAppStorageRoot()
                } else {
                    refreshCurrentDirectory()
                }
            }
            return
        }
        val currPath = getCurrentDirectoryPath() ?: "/"
        if (currPath == "/") return
        val parentPath = computeParentPath(currPath)
        backStack.clear()
        openAnyPath(parentPath, pushToBackStack = false)
    }

    private fun computeParentPath(normalizedPath: String): String {
        val clean = LocalAdbEngine.normalizeStoragePath(normalizedPath) ?: "/"
        if (clean == "/") return "/"
        val idx = clean.lastIndexOf('/')
        return if (idx <= 0) "/" else clean.substring(0, idx)
    }

    private fun refreshCurrentDirectory() {
        if (AppLockManager.isDuressSessionActive()) {
            currentItems = emptyList()
            selectedIds.clear()
            return
        }
        val frame = currentFrame ?: return
        if (frame.mode == SourceMode.APP_STORAGE && frame.localDir == null) {
            openAppStorageRoot()
            return
        }
        lastSelinuxDeniedMessage = null
        lastTraversalNotice = null
        val hasAll = hasAllFilesAccess()
        val adbReady = isAdbConnected()
        val currPath = getCurrentDirectoryPath()

        // Transparent routing: prefer local File API when allowed; seamlessly use UID 2000 ADB when connected
        val useAdbForPath = when (frame.mode) {
            SourceMode.APP_STORAGE, SourceMode.SAF_TREE -> false
            else -> {
                if (currPath == null) false
                else {
                    val tier = LocalAdbEngine.classifyPathTier(currPath, hasAllFilesAccess = hasAll)
                    when {
                        tier == LocalAdbEngine.PathTier.ADB_WRITABLE -> true
                        tier == LocalAdbEngine.PathTier.ROOT_READ_ONLY -> true
                        !hasAll && adbReady -> true
                        else -> false
                    }
                }
            }
        }

        if (frame.mode == SourceMode.INTERNAL_STORAGE && !hasAll && !adbReady) {
            currentItems = emptyList()
            selectedIds.clear()
            lastAdbGateMessage = null
            lastLoadedViaAdb = false
            lastAllFilesGateMessage = "Grant All Files Access or connect UID 2000 ADB to browse Internal Storage."
            updateHeaderText()
            setStatus("Access required")
            applyTheme(isDark)
            updateActionStates()
            return
        }
        lastAllFilesGateMessage = null

        if (useAdbForPath && !adbReady) {
            currentItems = emptyList()
            selectedIds.clear()
            lastLoadedViaAdb = false
            lastAdbGateMessage = getAdbUnavailableReason()
            updateHeaderText()
            setStatus("UID 2000 ADB required")
            applyTheme(isDark)
            updateActionStates()
            return
        }
        lastAdbGateMessage = null

        setStatus("Loading…")
        ioExecutor.execute {
            var errorNote: String? = null
            var selinuxMsg: String? = null
            var traversalNote: String? = null
            var loadedViaAdb = false
            val loaded: List<BrowserItem> = when {
                frame.mode == SourceMode.SAF_TREE -> {
                    val tUri = frame.treeUri
                    val docId = frame.documentId
                    if (tUri != null && docId != null) loadSafChildren(tUri, docId) else emptyList()
                }
                frame.mode == SourceMode.APP_STORAGE -> frame.localDir?.let { loadLocalChildren(it) } ?: emptyList()
                useAdbForPath && currPath != null -> {
                    loadedViaAdb = true
                    val res = loadAdbChildren(currPath, tieredRootMode = true)
                    errorNote = res.errorNote
                    selinuxMsg = res.selinuxMsg
                    traversalNote = res.traversalNotice
                    res.items
                }
                else -> {
                    val localDir = frame.localDir ?: File(currPath ?: LocalAdbEngine.INTERNAL_STORAGE_ROOT)
                    val localRes = loadLocalChildren(localDir)
                    if (localRes.isEmpty() && adbReady && currPath != null &&
                        (currPath.startsWith("${LocalAdbEngine.INTERNAL_STORAGE_ROOT}/Android") || currPath == LocalAdbEngine.INTERNAL_STORAGE_ROOT)
                    ) {
                        loadedViaAdb = true
                        val res = loadAdbChildren(currPath, tieredRootMode = true)
                        errorNote = res.errorNote
                        selinuxMsg = res.selinuxMsg
                        traversalNote = res.traversalNotice
                        res.items
                    } else {
                        localRes
                    }
                }
            }
            if (isDetached.get()) return@execute
            mainHandler.post {
                if (isDetached.get()) return@post
                lastLoadedViaAdb = loadedViaAdb
                currentItems = sortItems(loaded)
                lastSelinuxDeniedMessage = selinuxMsg
                lastTraversalNotice = traversalNote
                selectedIds.retainAll(currentItems.map { it.id }.toSet())
                updateHeaderText()
                if (selinuxMsg != null) {
                    setStatus(selinuxMsg)
                } else if (traversalNote != null) {
                    setStatus(traversalNote)
                } else if (errorNote != null) {
                    setStatus(errorNote)
                } else {
                    val visibleCount = getFilteredItems().size
                    val tierSuffix = when {
                        loadedViaAdb && getCurrentPathTier() == LocalAdbEngine.PathTier.ROOT_READ_ONLY -> "RO • UID 2000"
                        loadedViaAdb -> "UID 2000"
                        else -> "free ${formatBytes(queryAvailableBytes())}"
                    }
                    setStatus("$visibleCount item(s) • $tierSuffix")
                }
                applyTheme(isDark)
                updateActionStates()
            }
        }
    }

    private data class AdbLoadResult(
        val items: List<BrowserItem>,
        val errorNote: String?,
        val selinuxMsg: String?,
        val traversalNotice: String?
    )

    private fun getAdbUnavailableReason(): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return "Android 12+ (API 31+) is required for Wireless ADB UID 2000 access."
        }
        val engine = transportClientProvider()
        if (engine == null || !engine.isConnected()) {
            val targetPath = getCurrentDirectoryPath() ?: "/"
            return "UID 2000 ADB is disconnected. Connect in the ADB tab to browse $targetPath."
        }
        return null
    }

    private fun isCurrentAdbMode(): Boolean =
        sourceMode == SourceMode.ADB_DATA || sourceMode == SourceMode.ADB_OBB || sourceMode == SourceMode.ADB_ROOT || lastLoadedViaAdb

    private fun getCurrentDirectoryPath(): String? {
        val frame = currentFrame ?: return null
        val raw = frame.adbPath ?: frame.localDir?.absolutePath ?: return null
        return LocalAdbEngine.normalizeStoragePath(raw) ?: raw
    }

    private fun getCurrentPathTier(): LocalAdbEngine.PathTier {
        val frame = currentFrame ?: return LocalAdbEngine.PathTier.BLOCKED
        if (frame.mode == SourceMode.APP_STORAGE || frame.mode == SourceMode.SAF_TREE) {
            return LocalAdbEngine.PathTier.DIRECT_WRITABLE
        }
        val raw = frame.adbPath ?: frame.localDir?.absolutePath ?: return LocalAdbEngine.PathTier.BLOCKED
        return LocalAdbEngine.classifyPathTier(raw, hasAllFilesAccess = hasAllFilesAccess())
    }

    private fun isCurrentRootReadOnly(): Boolean =
        getCurrentPathTier() == LocalAdbEngine.PathTier.ROOT_READ_ONLY

    private fun loadAdbChildren(
        rawDir: String,
        tieredRootMode: Boolean = true
    ): AdbLoadResult {
        val engine = transportClientProvider() ?: return AdbLoadResult(emptyList(), "Local ADB engine unavailable", null, null)
        if (!engine.isConnected()) return AdbLoadResult(emptyList(), "Local ADB disconnected", null, null)
        val safeDir = if (tieredRootMode) {
            LocalAdbEngine.normalizeStoragePath(rawDir)
        } else {
            LocalAdbEngine.confineAndroidDataOrObbPath(rawDir)
        } ?: return AdbLoadResult(emptyList(), "Blocked unsafe directory path", null, null)

        val cmd = if (tieredRootMode) {
            LocalAdbEngine.buildToyboxListCommandTiered(safeDir)
        } else {
            LocalAdbEngine.buildToyboxListCommand(safeDir)
        }
        val res = engine.exec(cmd, timeoutMs = 20_000L)
        if (res.errorMessage != null) {
            return AdbLoadResult(emptyList(), "ADB error: ${res.errorMessage}", null, null)
        }
        if (res.timedOut) {
            return AdbLoadResult(emptyList(), "ADB directory listing timed out", null, null)
        }

        // Preserve valid stdout even when exitCode != 0 (mixed root folders like / or /storage)
        var entries = if (tieredRootMode) {
            LocalAdbEngine.parseToyboxStatListingTiered(res.stdout, safeDir)
        } else {
            LocalAdbEngine.parseToyboxStatListing(res.stdout, safeDir)
        }
        var combinedStderr = res.stderr
        var lastExit = res.exitCode

        // Secondary fallback: trailing-slash ls -la (handles older Toybox & symlinked dirs)
        if (entries.isEmpty() && tieredRootMode) {
            val lsRes = engine.exec(LocalAdbEngine.buildLsFallbackCommand(safeDir), timeoutMs = 20_000L)
            if (lsRes.errorMessage == null && !lsRes.timedOut) {
                val lsEntries = LocalAdbEngine.parseLsLaListing(lsRes.stdout, safeDir)
                if (lsEntries.isNotEmpty()) {
                    entries = lsEntries
                }
                if (lsRes.stderr.isNotBlank()) combinedStderr = lsRes.stderr
                lastExit = lsRes.exitCode
            }
        }

        // 0711 traversal probe & synthesis for /storage/emulated -> 0 and /data -> local
        var traversalNotice: String? = null
        if (entries.isEmpty() && tieredRootMode) {
            val probeCmd = LocalAdbEngine.buildTraversalProbeCommand(safeDir)
            if (probeCmd != null) {
                val probeRes = engine.exec(probeCmd, timeoutMs = 8_000L)
                val synth = LocalAdbEngine.synthesizeTraversableChildren(safeDir, probeRes.stdout)
                if (synth.isNotEmpty()) {
                    entries = synth
                    traversalNotice = "0711 traverse-only folder • showing accessible child"
                }
            }
        }

        val readOnlyDir = LocalAdbEngine.classifyPathTier(safeDir, hasAllFilesAccess = hasAllFilesAccess()) == LocalAdbEngine.PathTier.ROOT_READ_ONLY
        val items = entries.map { entry ->
            BrowserItem(
                id = "adb:${entry.fullPath}",
                name = entry.name,
                isDirectory = entry.isDirectory,
                sizeBytes = entry.sizeBytes,
                lastModifiedMs = entry.lastModifiedMs,
                mimeType = if (entry.isDirectory) "inode/directory" else guessMimeType(entry.name, null),
                adbPath = entry.fullPath,
                isSymlink = entry.isSymlink,
                isReadOnlyHeader = readOnlyDir
            )
        }
        val selinuxDenied = items.isEmpty() &&
            LocalAdbEngine.isSelinuxPermissionDenied(combinedStderr, res.stdout, lastExit)
        val selinuxMsg = if (selinuxDenied) LocalAdbEngine.SELINUX_DENIED_MESSAGE else null
        val err = if (!selinuxDenied && traversalNotice == null && lastExit != 0 && items.isEmpty() && combinedStderr.isNotBlank()) {
            "Shell note: ${combinedStderr.trim().take(120)}"
        } else null
        return AdbLoadResult(items, err, selinuxMsg, traversalNotice)
    }

    private fun loadLocalChildren(dir: File): List<BrowserItem> {
        val list = dir.listFiles() ?: return emptyList()
        return list.map { f ->
            val isDir = f.isDirectory
            BrowserItem(
                id = "file:${f.absolutePath}",
                name = f.name,
                isDirectory = isDir,
                sizeBytes = if (f.isFile) f.length() else 0L,
                lastModifiedMs = f.lastModified(),
                mimeType = if (isDir) "inode/directory" else guessMimeType(f.name, null),
                localFile = f,
                childCount = if (isDir) (f.list()?.size ?: -1) else -1
            )
        }
    }

    private fun loadSafChildren(treeUri: Uri, parentDocId: String): List<BrowserItem> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        val results = mutableListOf<BrowserItem>()
        runCatching {
            activity.contentResolver.query(childrenUri, projection, null, null, null)?.use { c ->
                val idCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                val modCol = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                while (c.moveToNext()) {
                    val docId = if (idCol >= 0) c.getString(idCol).orEmpty() else continue
                    val name = if (nameCol >= 0) c.getString(nameCol).orEmpty().ifBlank { docId } else docId
                    val mime = if (mimeCol >= 0) c.getString(mimeCol).orEmpty() else ""
                    val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                    val size = if (sizeCol >= 0 && !c.isNull(sizeCol)) c.getLong(sizeCol) else -1L
                    val mod = if (modCol >= 0 && !c.isNull(modCol)) c.getLong(modCol) else 0L
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                    results.add(
                        BrowserItem(
                            id = "saf:${docUri}",
                            name = name,
                            isDirectory = isDir,
                            sizeBytes = if (isDir) 0L else size,
                            lastModifiedMs = mod,
                            mimeType = if (isDir) mime else guessMimeType(name, mime),
                            documentUri = docUri
                        )
                    )
                }
            }
        }
        return results
    }

    private fun renderSafBookmarkChips() {
        // Rendered inside Quick-Jump sheet in the minimal Files UI.
    }

    private fun renderAdbGateCard(message: String) {
        val gateCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = makeRoundedBg(
                if (isDark) "#141821" else "#EFF6FF",
                if (isDark) "#1E3A5F" else "#93C5FD",
                12f
            )
        }
        val heading = TextView(activity).apply {
            text = "UID 2000 ADB Required"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(if (isDark) "#F2F2F5" else "#0F172A"))
        }
        val body = TextView(activity).apply {
            text = message
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor(if (isDark) "#B4B9C7" else "#334155"))
            setPadding(0, dp(6), 0, dp(10))
        }
        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val btnOpenAdb = Button(activity).apply {
            isAllCaps = false
            text = "Open ADB Tab"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            background = makeRoundedBg("#0D9488", "#14B8A6", 10f)
            setTextColor(Color.WHITE)
            setOnClickListener { onOpenAdbTab() }
        }
        val btnRetry = Button(activity).apply {
            isAllCaps = false
            text = "Retry"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            background = makeRoundedBg(if (isDark) "#1E222E" else "#E2E8F0", if (isDark) "#334155" else "#CBD5E1", 10f)
            setTextColor(Color.parseColor(if (isDark) "#E2E8F0" else "#0F172A"))
            setOnClickListener { refreshCurrentDirectory() }
        }
        btnRow.addView(btnOpenAdb, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f).apply { marginEnd = dp(8) })
        btnRow.addView(btnRetry, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.8f))
        gateCard.addView(heading)
        gateCard.addView(body)
        gateCard.addView(btnRow, matchWrap())
        listContainer.addView(gateCard, matchWrap())
    }

    private fun renderAllFilesAccessGateCard(message: String) {
        // Dual-CTA empty state: Grant All Files Access + Open ADB Tab + Refresh
        val gateCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = makeRoundedBg(
                if (isDark) "#181524" else "#EFF6FF",
                if (isDark) "#3730A3" else "#93C5FD",
                12f
            )
        }
        gateCard.addView(TextView(activity).apply {
            text = "Storage Access Required"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(if (isDark) "#F2F2F5" else "#0F172A"))
        })
        gateCard.addView(TextView(activity).apply {
            text = message
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor(if (isDark) "#B4B9C7" else "#334155"))
            setPadding(0, dp(6), 0, dp(10))
        })
        val btnRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val btnGrant = Button(activity).apply {
            isAllCaps = false
            text = "Grant All Files Access"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            background = makeRoundedBg("#2563EB", "#3B82F6", 10f)
            setTextColor(Color.WHITE)
            setOnClickListener { openAllFilesAccessSettings() }
        }
        val btnOpenAdb = Button(activity).apply {
            isAllCaps = false
            text = "Open ADB Tab"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            background = makeRoundedBg("#0D9488", "#14B8A6", 10f)
            setTextColor(Color.WHITE)
            setOnClickListener { onOpenAdbTab() }
        }
        btnRow.addView(btnGrant, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.25f).apply { marginEnd = dp(8) })
        btnRow.addView(btnOpenAdb, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        gateCard.addView(btnRow, matchWrap(bottom = dp(6)))
        val btnRetry = Button(activity).apply {
            isAllCaps = false
            text = "Refresh"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            background = makeRoundedBg(if (isDark) "#1E222E" else "#E2E8F0", if (isDark) "#334155" else "#CBD5E1", 10f)
            setTextColor(Color.parseColor(if (isDark) "#E2E8F0" else "#0F172A"))
            setOnClickListener { refreshCurrentDirectory() }
        }
        gateCard.addView(btnRetry, matchWrap())
        listContainer.addView(gateCard, matchWrap())
    }

    private fun renderSelinuxDeniedCard(message: String) {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = makeRoundedBg(
                if (isDark) "#221810" else "#FEF3C7",
                if (isDark) "#92400E" else "#F59E0B",
                12f
            )
        }
        card.addView(TextView(activity).apply {
            text = message
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(if (isDark) "#FBBF24" else "#92400E"))
        })
        card.addView(TextView(activity).apply {
            text = "This path is protected by kernel SELinux policy under UID 2000 shell. Use .. to return to the parent directory."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(Color.parseColor(if (isDark) "#E5D3B3" else "#78350F"))
            setPadding(0, dp(4), 0, dp(8))
        })
        val btnUp = Button(activity).apply {
            isAllCaps = false
            text = "Go Back"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            background = makeRoundedBg(if (isDark) "#2C2014" else "#FDE68A", if (isDark) "#92400E" else "#D97706", 10f)
            setTextColor(Color.parseColor(if (isDark) "#FDE68A" else "#78350F"))
            setOnClickListener { navigateUp() }
        }
        card.addView(btnUp, matchWrap())
        listContainer.addView(card, matchWrap())
    }

    private fun getFilteredItems(): List<BrowserItem> {
        val q = searchQuery.trim().lowercase(Locale.ROOT)
        return currentItems.filter { item ->
            (showHidden || !item.name.startsWith(".")) &&
                (q.isEmpty() || item.name.lowercase(Locale.ROOT).contains(q))
        }
    }

    private fun folderAccentColor(name: String, isSymlink: Boolean): String {
        if (isSymlink) return "#38BDF8"
        return when (name.lowercase(Locale.ROOT)) {
            "android" -> "#22C55E"
            "dcim", "pictures", "screenshots" -> "#F59E0B"
            "download", "downloads" -> "#3B82F6"
            "music", "ringtones", "alarms", "notifications", "podcasts" -> "#A855F7"
            "movies", "recordings", "video" -> "#EC4899"
            "documents" -> "#06B6D4"
            else -> "#EAB308"
        }
    }

    private fun renderFileRows() {
        listContainer.removeAllViews()
        val allFilesGate = lastAllFilesGateMessage
        if (sourceMode == SourceMode.INTERNAL_STORAGE && allFilesGate != null) {
            renderAllFilesAccessGateCard(allFilesGate)
            return
        }
        val gateMsg = lastAdbGateMessage
        if (gateMsg != null && (isCurrentAdbMode() || !hasAllFilesAccess())) {
            renderAdbGateCard(gateMsg)
            return
        }
        val selinuxMsg = lastSelinuxDeniedMessage
        if (selinuxMsg != null && currentItems.isEmpty()) {
            renderSelinuxDeniedCard(selinuxMsg)
            return
        }

        val textPrimary = Color.parseColor(if (isDark) "#F2F2F5" else "#0F172A")
        val textMuted = Color.parseColor(if (isDark) "#8A8A98" else "#475569")
        val dividerHex = if (isDark) "#18181F" else "#E2E8F0"
        val selBg = if (isDark) "#122335" else "#DBEAFE"

        if (isCurrentRootReadOnly()) {
            val roBanner = TextView(activity).apply {
                text = "READ-ONLY SYSTEM • View & Copy allowed"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                typeface = Typeface.MONOSPACE
                fontFeatureSettings = "tnum"
                setTextColor(Color.parseColor(if (isDark) "#FBBF24" else "#92400E"))
                background = makeRoundedBg(
                    if (isDark) "#221810" else "#FEF3C7",
                    if (isDark) "#92400E" else "#F59E0B",
                    8f
                )
                setPadding(dp(10), dp(5), dp(10), dp(5))
            }
            listContainer.addView(roBanner, matchWrap(bottom = dp(6)))
        }
        lastTraversalNotice?.let { note ->
            val noteTv = TextView(activity).apply {
                text = note
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                typeface = Typeface.MONOSPACE
                fontFeatureSettings = "tnum"
                setTextColor(Color.parseColor(if (isDark) "#67E8F9" else "#0E7490"))
                background = makeRoundedBg(
                    if (isDark) "#0E1D24" else "#ECFEFF",
                    if (isDark) "#155E75" else "#67E8F9",
                    8f
                )
                setPadding(dp(10), dp(5), dp(10), dp(5))
            }
            listContainer.addView(noteTv, matchWrap(bottom = dp(6)))
        }

        // Up row ('..') when not at '/' and enabled in Files Settings
        if (filesSettings.showParentRow && canNavigateUp()) {
            val upRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(48)
                setPadding(dp(6), dp(4), dp(6), dp(4))
                isClickable = true
                isFocusable = true
                setOnClickListener { navigateUp() }
            }
            upRow.addView(TextView(activity).apply {
                text = "↑"
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#22C55E"))
                background = makeRoundedBg(if (isDark) "#112116" else "#DCFCE7", if (isDark) "#166534" else "#86EFAC", 8f)
                layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginEnd = dp(12) }
            })
            upRow.addView(TextView(activity).apply {
                text = ".."
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                setTypeface(null, Typeface.BOLD)
                setTextColor(textPrimary)
            })
            listContainer.addView(upRow, matchWrap())
            listContainer.addView(View(activity).apply {
                setBackgroundColor(Color.parseColor(dividerHex))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
            })
        }

        val items = getFilteredItems()
        if (items.isEmpty()) {
            val empty = TextView(activity).apply {
                text = when {
                    searchQuery.isNotBlank() -> "No matches for \"$searchQuery\"."
                    isCurrentRootReadOnly() -> "Empty directory."
                    else -> "Empty folder. Tap + to create."
                }
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(textMuted)
                setPadding(dp(10), dp(20), dp(10), dp(20))
            }
            listContainer.addView(empty)
            return
        }

        val isFavSet = loadFavorites().map { it.path }.toSet()
        if (viewMode == ViewMode.GRID) {
            val cols = 3
            items.chunked(cols).forEach { chunk ->
                val gridRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                chunk.forEach { item ->
                    gridRow.addView(buildGridTile(item, textPrimary, textMuted, selBg, isFavSet))
                }
                repeat(cols - chunk.size) {
                    gridRow.addView(View(activity).apply {
                        layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
                    })
                }
                listContainer.addView(gridRow, matchWrap(bottom = dp(6)))
            }
            return
        }

        val compact = viewMode == ViewMode.COMPACT
        val itemSizeCfg = filesSettings.listItemSize
        val fontCfg = filesSettings.fontSize
        val rowMinDp = if (compact) (itemSizeCfg.rowMinDp - 8).coerceAtLeast(40) else itemSizeCfg.rowMinDp
        val badgeDp = if (compact) (itemSizeCfg.badgeDp - 6).coerceAtLeast(24) else itemSizeCfg.badgeDp
        items.forEach { item ->
            val selected = selectedIds.contains(item.id)
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(rowMinDp)
                setPadding(dp(6), dp(if (compact) 4 else 7), dp(6), dp(if (compact) 4 else 7))
                if (selected) setBackgroundColor(Color.parseColor(selBg))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    if (multiSelectMode) toggleSelection(item) else onItemTapped(item)
                }
                setOnLongClickListener {
                    showItemActionsDialog(item)
                    true
                }
            }

            if (multiSelectMode && !item.isSymlink) {
                val cb = CheckBox(activity).apply {
                    isChecked = selected
                    isClickable = false
                    isFocusable = false
                    minimumWidth = dp(36)
                    minimumHeight = dp(36)
                }
                row.addView(cb)
            }

            val iconBadge = makeItemBadgeWithThumbnail(item, compact, badgeDp)
            row.addView(iconBadge, LinearLayout.LayoutParams(dp(badgeDp), dp(badgeDp)).apply {
                marginEnd = dp(12)
            })

            val textCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val itemPath = item.adbPath ?: item.localFile?.absolutePath
            val star = if (itemPath != null && isFavSet.contains(itemPath)) " ★" else ""
            textCol.addView(TextView(activity).apply {
                text = item.name + star
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) (fontCfg.titleSp - 1f).coerceAtLeast(11.5f) else fontCfg.titleSp)
                setTypeface(null, Typeface.NORMAL)
                setTextColor(textPrimary)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
            })
            if (!compact) {
                val subLeft = when {
                    item.isSymlink -> "symlink"
                    item.isDirectory && item.childCount == 0 -> "Empty"
                    item.isDirectory && item.childCount > 0 -> "${item.childCount} item${if (item.childCount == 1) "" else "s"}"
                    item.isDirectory -> "Folder"
                    !filesSettings.showSize -> ""
                    item.sizeBytes >= 0L -> formatBytes(item.sizeBytes)
                    else -> "size?"
                }
                val subRight = formatCompactDate(item.lastModifiedMs)
                if (subLeft.isNotEmpty() || subRight.isNotEmpty()) {
                    val metaRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                    metaRow.addView(TextView(activity).apply {
                        text = subLeft
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, fontCfg.metaSp)
                        typeface = Typeface.MONOSPACE
                        fontFeatureSettings = "tnum"
                        setTextColor(textMuted)
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    })
                    metaRow.addView(TextView(activity).apply {
                        text = subRight
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, (fontCfg.metaSp - 0.5f).coerceAtLeast(9.5f))
                        typeface = Typeface.MONOSPACE
                        fontFeatureSettings = "tnum"
                        setTextColor(textMuted)
                    })
                    textCol.addView(metaRow)
                }
            }
            row.addView(textCol)
            if (compact) {
                row.addView(TextView(activity).apply {
                    text = if (item.isDirectory) "▸" else formatBytes(item.sizeBytes)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    typeface = Typeface.MONOSPACE
                    fontFeatureSettings = "tnum"
                    setTextColor(textMuted)
                    setPadding(dp(8), 0, dp(2), 0)
                })
            }
            listContainer.addView(row, matchWrap())
            listContainer.addView(View(activity).apply {
                setBackgroundColor(Color.parseColor(dividerHex))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
            })
        }
    }

    private fun buildGridTile(
        item: BrowserItem,
        textPrimary: Int,
        textMuted: Int,
        selBg: String,
        isFavSet: Set<String>
    ): LinearLayout {
        val selected = selectedIds.contains(item.id)
        val tile = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(6), dp(10), dp(6), dp(8))
            minimumHeight = dp(92)
            background = makeRoundedBg(
                if (selected) selBg else if (isDark) "#0E0E12" else "#FFFFFF",
                if (selected) "#3B82F6" else if (isDark) "#1E1E26" else "#E2E8F0",
                10f
            )
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(2); marginEnd = dp(2)
            }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                if (multiSelectMode) toggleSelection(item) else onItemTapped(item)
            }
            setOnLongClickListener {
                showItemActionsDialog(item)
                true
            }
        }
        tile.addView(makeItemBadgeView(item, compact = false), LinearLayout.LayoutParams(dp(40), dp(40)).apply {
            bottomMargin = dp(6)
        })
        val itemPath = item.adbPath ?: item.localFile?.absolutePath
        val star = if (itemPath != null && isFavSet.contains(itemPath)) "★ " else ""
        tile.addView(TextView(activity).apply {
            text = star + item.name
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(textPrimary)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.MIDDLE
        })
        if (!item.isDirectory && item.sizeBytes >= 0L) {
            tile.addView(TextView(activity).apply {
                text = formatBytes(item.sizeBytes)
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                typeface = Typeface.MONOSPACE
                fontFeatureSettings = "tnum"
                setTextColor(textMuted)
            })
        }
        return tile
    }

    private fun makeItemBadgeView(item: BrowserItem, compact: Boolean): TextView {
        val label: String
        val fillHex: String
        val strokeHex: String
        val fgHex: String
        when {
            item.isSymlink -> {
                label = "↪"
                fillHex = if (isDark) "#0F2230" else "#E0F2FE"
                strokeHex = "#0284C7"
                fgHex = "#38BDF8"
            }
            item.isDirectory -> {
                val fColor = filesSettings.folderIconColor
                val accent = if (fColor == FilesSettingsConfig.FolderColor.DEFAULT) {
                    folderAccentColor(item.name, false)
                } else {
                    if (isDark) fColor.darkFg else fColor.lightFg
                }
                label = when (item.name.lowercase(Locale.ROOT)) {
                    "android" -> "A"
                    "download", "downloads" -> "↓"
                    "music", "ringtones" -> "♪"
                    "dcim", "pictures" -> "▣"
                    "movies", "recordings" -> "▶"
                    "documents" -> "≡"
                    else -> "▭"
                }
                fillHex = accent
                strokeHex = if (fColor == FilesSettingsConfig.FolderColor.DEFAULT) accent else fColor.stroke
                fgHex = "#0B0F17"
            }
            PureArchiveEngine.isInstallablePackageName(item.name) -> {
                label = "APK"
                fillHex = if (isDark) "#132A1B" else "#DCFCE7"
                strokeHex = "#16A34A"
                fgHex = if (isDark) "#4ADE80" else "#15803D"
            }
            PureArchiveEngine.isSplitFirstPartName(item.name) || PureArchiveEngine.isArchiveExtension(item.name) -> {
                label = "ARC"
                fillHex = if (isDark) "#2B1D0E" else "#FEF3C7"
                strokeHex = "#D97706"
                fgHex = if (isDark) "#FBBF24" else "#B45309"
            }
            item.name.lowercase(Locale.ROOT).endsWith(".7z") -> {
                label = "7Z"
                fillHex = if (isDark) "#2A1818" else "#FEE2E2"
                strokeHex = "#DC2626"
                fgHex = if (isDark) "#FCA5A5" else "#B91C1C"
            }
            isTextLikeFile(item.name) -> {
                label = "TXT"
                fillHex = if (isDark) "#132033" else "#DBEAFE"
                strokeHex = "#2563EB"
                fgHex = if (isDark) "#93C5FD" else "#1D4ED8"
            }
            else -> {
                label = item.name.substringAfterLast('.', "").take(3).uppercase(Locale.ROOT).ifBlank { "FILE" }
                fillHex = if (isDark) "#1C1C24" else "#E2E8F0"
                strokeHex = if (isDark) "#2E2E3A" else "#CBD5E1"
                fgHex = if (isDark) "#CBD5E1" else "#334155"
            }
        }
        return TextView(activity).apply {
            text = label
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (label.length <= 1) (if (compact) 14f else 17f) else 9.5f)
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor(fgHex))
            background = makeRoundedBg(fillHex, strokeHex, 8f)
        }
    }

    private fun toggleSelection(item: BrowserItem) {
        if (item.isSymlink) return
        if (selectedIds.contains(item.id)) selectedIds.remove(item.id) else selectedIds.add(item.id)
        updateActionStates()
        applyTheme(isDark)
    }

    private fun onItemTapped(item: BrowserItem) {
        if (item.isSymlink) {
            if (item.adbPath != null && isAdbConnected()) {
                probeAndNavigateSymlink(item.adbPath, item.name)
            } else {
                Toast.makeText(activity, "Symlinks are read-only and cannot be modified", Toast.LENGTH_SHORT).show()
            }
            return
        }
        if (item.isDirectory) {
            navigateInto(item)
            return
        }
        val isArc = PureArchiveEngine.isArchiveExtension(item.name)
        if (isArc && filesSettings.archiveOpenAction == FilesSettingsConfig.ArchiveOpenAction.VIEW_CONTENTS) {
            showItemActionsDialog(item)
            return
        }
        if (!isArc && isTextLikeFile(item.name) && filesSettings.fileOpenAction == FilesSettingsConfig.FileOpenAction.TEXT_VIEWER) {
            val tier = item.adbPath?.let { LocalAdbEngine.classifyPathTier(it, hasAllFilesAccess()) }
                ?: LocalAdbEngine.PathTier.DIRECT_WRITABLE
            openInTextEditor(item, tier)
            return
        }
        showItemActionsDialog(item)
    }

    private fun isTextLikeFile(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext in setOf(
            "txt", "log", "json", "xml", "md", "ini", "conf", "cfg", "prop", "sh",
            "kt", "java", "py", "js", "ts", "tsx", "jsx", "css", "html", "htm",
            "csv", "yaml", "yml", "toml", "env", "gradle", "kts", "sql", "bat", "rc"
        )
    }

    private fun show7zReadOnlyNotice() {
        showThemedConfirmDialog(
            title = ".7z Format Notice",
            message = "Creating or extracting .7z requires native C++ libraries not bundled in this zero-.so build. Use .zip or .tar.gz, or open existing .7z files with an external app.",
            positiveLabel = "OK",
            negativeLabel = null
        )
    }

    private fun showItemActionsDialog(item: BrowserItem) {
        val options = mutableListOf<String>()
        val lower = item.name.lowercase(Locale.ROOT)
        val isArchiveLike = PureArchiveEngine.isArchiveExtension(item.name) || PureArchiveEngine.isSplitFirstPartName(item.name)
        val isPackageLike = PureArchiveEngine.isInstallablePackageName(item.name)
        val isTextLike = !item.isDirectory && isTextLikeFile(item.name)
        val isAdbItem = item.adbPath != null
        val isRootMenu = sourceMode == SourceMode.APP_STORAGE && currentFrame?.localDir == null
        val itemPath = item.adbPath ?: item.localFile?.absolutePath
        val hasAll = hasAllFilesAccess()
        val itemTier = itemPath?.let { LocalAdbEngine.classifyPathTier(it, hasAllFilesAccess = hasAll) }
            ?: if (sourceMode == SourceMode.APP_STORAGE || sourceMode == SourceMode.SAF_TREE) {
                LocalAdbEngine.PathTier.DIRECT_WRITABLE
            } else LocalAdbEngine.PathTier.BLOCKED
        val isProtectedRoot = itemPath != null && LocalAdbEngine.isProtectedCriticalRoot(itemPath)
        val canMutate = !isRootMenu && !item.isSymlink && !item.isReadOnlyHeader &&
            itemTier != LocalAdbEngine.PathTier.ROOT_READ_ONLY &&
            !isProtectedRoot &&
            (!isAdbItem || item.adbPath?.let { LocalAdbEngine.canDeleteOrRenameTieredPath(it) } == true)
        val isFav = itemPath != null && loadFavorites().any { it.path == itemPath }

        // File-type-aware primary actions
        if (isPackageLike && !item.isDirectory) {
            options.add("Install")
            options.add("View contents")
        }
        if (isArchiveLike && !item.isDirectory && !lower.endsWith(".7z")) {
            options.add("View / Inspect")
            options.add("Extract here")
            options.add("Extract to…")
            options.add("Test archive")
            if (isEditableZipItem(item, canMutate)) {
                options.add("Edit ZIP (Add / Rename / Delete)…")
            }
        }
        if (isTextLike && !item.isSymlink) {
            options.add("View / Edit")
            if (BuildConfig.IS_FULL_EDITION && item.sizeBytes in 1L..262144L) {
                options.add("Send to Offline AI")
            }
        }
        if (!item.isDirectory && item.localFile != null) {
            val isImageLike = lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".webp")
            if (isImageLike) {
                options.add("Open in Ferrite Sketch")
            }
            if (isZipLikeName(item.name) && !PureArchiveEngine.isSplitFirstPartName(item.name)) {
                options.add("Extract Single Entry…")
            }
            options.add("Inspect APK / Digest…")
        }
        if (!item.isDirectory) {
            options.add("Open with… ↗")
        }
        if (!item.isSymlink) {
            options.add("Compress to *.zip")
            options.add("Compress to *.tar.gz")
            options.add("Compress to *.7z")
            options.add("Compress…")
        }
        if (!isRootMenu && !item.isSymlink) {
            options.add("Copy")
            if (canMutate) options.add("Cut")
        }
        if (canMutate) {
            options.add("Delete")
            options.add("Rename")
        }
        if (isAdbItem && !item.isDirectory) {
            options.add("Copy to App Workspace")
            options.add("Copy to SAF Folder…")
        } else if (!isAdbItem && !item.isDirectory && isAdbConnected()) {
            options.add("Copy to ADB Folder…")
        }
        options.add("Information")
        if (itemPath != null && !isRootMenu) {
            options.add(if (isFav) "Remove from Favorites" else "Add to Favorites")
        }

        showThemedListSheet(
            title = item.name,
            items = options,
            destructiveLabels = setOf("Delete")
        ) { which ->
            when (options[which]) {
                "Install" -> launchPackageInstall(item)
                "View contents", "View / Inspect" -> inspectArchive(item)
                "Extract here" -> extractArchiveToWorkspace(item)
                "Extract to…" -> showExtractTargetDialog(item)
                "Test archive" -> testArchiveIntegrity(item)
                "Edit ZIP (Add / Rename / Delete)…" -> showZipEditMenu(item)
                "Extract Single Entry…" -> promptExtractSingleZipEntry(item)
                "Inspect APK / Digest…" -> item.localFile?.let { f ->
                    ArchiveInspectorSheet.openInspectorDialog(activity, f, isDark, screenshotProtectionEnabled)?.let { activeDialogs.add(it) }
                }
                "Open in Ferrite Sketch" -> openItemInSketch(item)
                "Send to Offline AI" -> sendTextItemToOfflineAi(item)
                "View / Edit" -> openInTextEditor(item, itemTier)
                "Open with… ↗" -> openWithExternalApp(item)
                "Compress to *.zip" -> quickCompress(item, PureArchiveEngine.CreateFormat.ZIP)
                "Compress to *.tar.gz" -> quickCompress(item, PureArchiveEngine.CreateFormat.TAR_GZ)
                "Compress to *.7z" -> show7zReadOnlyNotice()
                "Compress…" -> openCompressDialog(singleOverride = listOf(item))
                "Copy" -> setClipboard(ClipboardOp.COPY, listOf(item))
                "Cut" -> setClipboard(ClipboardOp.MOVE, listOf(item))
                "Copy to App Workspace" -> copyOutAdbToWorkspace(item)
                "Copy to SAF Folder…" -> {
                    pendingSafCopyOutItem = item
                    pendingSafExtractArchive = null
                    onPickTreeUri()
                }
                "Copy to ADB Folder…" -> promptCopyItemToAdbFolder(item)
                "Information" -> showPropertiesDialog(item, itemTier)
                "Rename" -> promptRenameItem(item)
                "Delete" -> confirmDeleteItems(listOf(item))
                "Add to Favorites" -> if (itemPath != null) {
                    addFavorite(FavoriteItem(itemPath, item.name, item.isDirectory))
                    FerriteBannerHost.show(activity, "Added to Favorites", tone = FerriteBannerHost.Tone.SUCCESS, isDark = isDark)
                    renderFileRows()
                }
                "Remove from Favorites" -> if (itemPath != null) {
                    removeFavorite(itemPath)
                    FerriteBannerHost.show(activity, "Removed from Favorites", tone = FerriteBannerHost.Tone.INFO, isDark = isDark)
                    renderFileRows()
                }
            }
        }
    }

    private fun launchPackageInstall(item: BrowserItem) {
        if (item.adbPath != null) {
            stageAdbFileAndRun(item, "Preparing ${item.name}…") { stagedFile ->
                val authority = "${activity.packageName}.fileprovider"
                val uri = runCatching { FileProvider.getUriForFile(activity, authority, stagedFile) }.getOrNull()
                if (uri != null) {
                    onInstallPackageUri(uri, item.name)
                } else {
                    Toast.makeText(activity, "Could not prepare package URI", Toast.LENGTH_SHORT).show()
                }
            }
            return
        }
        val uri = resolveReadableUri(item)
        if (uri != null) {
            onInstallPackageUri(uri, item.name)
        } else {
            Toast.makeText(activity, "Could not prepare package URI", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showExtractTargetDialog(item: BrowserItem) {
        val opts = mutableListOf("Extract to App Workspace", "Extract to SAF Folder…")
        if (isAdbConnected()) opts.add("Extract to ADB Folder…")
        showThemedListSheet(title = "Extract ${item.name}", items = opts) { idx ->
            when (opts[idx]) {
                "Extract to App Workspace" -> extractArchiveToWorkspace(item)
                "Extract to SAF Folder…" -> {
                    pendingSafExtractArchive = item
                    pendingSafCopyOutItem = null
                    onPickTreeUri()
                }
                "Extract to ADB Folder…" -> promptExtractToAdbFolder(item)
            }
        }
    }

    private fun quickCompress(item: BrowserItem, fmt: PureArchiveEngine.CreateFormat) {
        val ext = if (fmt == PureArchiveEngine.CreateFormat.TAR_GZ) ".tar.gz" else ".zip"
        val base = item.name.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val suggested = base + ext
        val mime = if (fmt == PureArchiveEngine.CreateFormat.TAR_GZ) "application/gzip" else "application/zip"
        showThemedListSheet(
            title = "Save $suggested",
            items = listOf("Save to Current Folder (if writable)", "Save to App Workspace", "Choose SAF Location…")
        ) { which ->
            when (which) {
                0 -> {
                    val localDir = currentFrame?.localDir
                    if (localDir != null && !isCurrentRootReadOnly() && hasAllFilesAccess()) {
                        runCompressOperation(listOf(item), fmt, outputUri = null, outputFile = File(localDir, suggested), encryptPassword = null)
                    } else {
                        runCompressOperation(listOf(item), fmt, outputUri = null, outputFile = File(getWorkspaceDir(), suggested), encryptPassword = null)
                    }
                }
                1 -> runCompressOperation(listOf(item), fmt, outputUri = null, outputFile = File(getWorkspaceDir(), suggested), encryptPassword = null)
                2 -> {
                    pendingCompress = PendingCompressRequest(fmt, listOf(item), encryptPassword = null)
                    onPickCreateArchiveUri(mime, suggested)
                }
            }
        }
    }

    private fun isZipLikeName(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return lower.endsWith(".zip") || lower.endsWith(".jar") || PureArchiveEngine.isSplitFirstPartName(name)
    }

    private fun isEditableZipItem(item: BrowserItem, canMutate: Boolean): Boolean {
        if (!canMutate || item.isDirectory || item.isSymlink) return false
        val lower = item.name.lowercase(Locale.ROOT)
        if (!lower.endsWith(".zip") || PureArchiveEngine.isSplitFirstPartName(item.name)) return false
        return item.localFile != null || item.adbPath != null
    }

    private fun inspectArchive(item: BrowserItem) {
        if (!startBusy("Inspecting ${item.name}…")) return
        val local = item.localFile
        val canMutate = !item.isSymlink && !item.isReadOnlyHeader &&
            (item.adbPath?.let { LocalAdbEngine.canDeleteOrRenameTieredPath(it) }
                ?: local?.absolutePath?.let {
                    val tier = LocalAdbEngine.classifyPathTier(it, hasAllFilesAccess = hasAllFilesAccess())
                    tier != LocalAdbEngine.PathTier.ROOT_READ_ONLY && !LocalAdbEngine.isProtectedCriticalRoot(it)
                } ?: false)
        ioExecutor.execute {
            var splitPartCount = 1
            val result = if (local != null && isZipLikeName(item.name)) {
                runCatching {
                    val (src, parts) = PureArchiveEngine.openSeekableArchive(local)
                    splitPartCount = parts.size
                    src.use { PureArchiveEngine.listZipEntriesSeekable(it, 1000) }
                }.getOrElse { t ->
                    PureArchiveEngine.ArchiveInspectionResult(
                        format = PureArchiveEngine.ArchiveFormat.ZIP,
                        entries = emptyList(),
                        totalDeclaredBytes = 0L,
                        unsupportedReason = "Could not read ZIP directory: ${t.message ?: t.javaClass.simpleName}"
                    )
                }
            } else {
                withArchiveSourceFile(item) { streamProvider ->
                    PureArchiveEngine.listEntries(
                        streamProvider = streamProvider,
                        fileName = item.name,
                        maxEntries = 1000
                    )
                }
            }
            finishBusyOnMain {
                if (result == null) return@finishBusyOnMain
                if (result.isEncrypted && result.entries.isEmpty()) {
                    promptArchivePasswordDialog(
                        item = item,
                        title = "Encrypted ZIP",
                        subtitle = "Enter the password to test or extract ${item.name} (WinZip AES-256 & ZipCrypto supported)."
                    )
                    return@finishBusyOnMain
                }
                if (result.unsupportedReason != null) {
                    showExternalFallbackDialog(
                        title = "External App Recommended",
                        body = result.unsupportedReason,
                        item = item
                    )
                    return@finishBusyOnMain
                }
                val lines = StringBuilder()
                lines.append("Format: ").append(PureArchiveEngine.formatLabel(result.format))
                if (splitPartCount > 1) lines.append(" [SPLIT ×").append(splitPartCount).append("]")
                if (result.isEncrypted) lines.append(" [ENC]")
                lines.append(" • Entries: ").append(result.entries.size)
                if (result.truncated) lines.append("+")
                lines.append("\nTotal declared: ").append(formatBytes(result.totalDeclaredBytes))
                if (result.skippedLinkCount > 0) {
                    lines.append("\nLinks skipped safely on extract: ").append(result.skippedLinkCount)
                }
                if (result.isEncrypted) {
                    lines.append("\nPassword required for extraction or integrity test.")
                }
                lines.append("\n\n")
                result.entries.take(80).forEach { e ->
                    val prefix = when {
                        e.isLink -> "[LINK-SKIP] "
                        e.isDirectory -> "[DIR] "
                        else -> ""
                    }
                    val sz = if (!e.isDirectory && !e.isLink && e.sizeBytes >= 0L) " (${formatBytes(e.sizeBytes)})" else ""
                    lines.append(prefix).append(e.path).append(sz).append("\n")
                }
                if (result.entries.size > 80) {
                    lines.append("… and ${result.entries.size - 80} more entries")
                }
                val editable = isEditableZipItem(item, canMutate)
                showThemedConfirmDialog(
                    title = item.name,
                    message = lines.toString(),
                    positiveLabel = "Extract Workspace",
                    neutralLabel = if (editable) "Edit ZIP…" else "Test Integrity",
                    negativeLabel = "Close",
                    monospaceMessage = true,
                    onPositive = {
                        if (result.isEncrypted) {
                            promptArchivePasswordDialog(item, "Unlock & Extract", "Enter password for ${item.name}")
                        } else {
                            extractArchiveToWorkspace(item)
                        }
                    },
                    onNeutral = {
                        if (editable) {
                            showZipEditMenu(item)
                        } else if (result.isEncrypted) {
                            promptArchivePasswordDialog(item, "Unlock & Test", "Enter password to verify ${item.name}")
                        } else {
                            testArchiveIntegrity(item)
                        }
                    }
                )
            }
        }
    }

    private fun testArchiveIntegrity(item: BrowserItem, password: String? = null) {
        val effectivePw = password ?: ArchiveInspectorSheet.getSessionPassword("${item.name}:${item.sizeBytes}")
        if (!startBusy("Testing ${item.name}…")) return
        var lastTick = 0L
        val local = item.localFile
        ioExecutor.execute {
            val res = if (local != null && isZipLikeName(item.name)) {
                runCatching {
                    PureArchiveEngine.openSeekableArchive(local).first.use { src ->
                        PureArchiveEngine.extractZipSeekable(
                            source = src,
                            destDir = null,
                            sink = null,
                            password = effectivePw,
                            cancelFlag = cancelOpFlag,
                            onProgress = { count, bytes, name ->
                                val now = System.currentTimeMillis()
                                if (now - lastTick >= PROGRESS_THROTTLE_MS) {
                                    lastTick = now
                                    postProgress("Testing #$count • ${formatBytes(bytes)} • $name")
                                }
                            }
                        )
                    }
                }.getOrElse { t ->
                    PureArchiveEngine.ArchiveOperationResult(false, PureArchiveEngine.ArchiveFormat.ZIP, errorCode = PureArchiveEngine.ErrorCode.CORRUPT_ARCHIVE, message = t.message ?: t.javaClass.simpleName)
                }
            } else {
                withArchiveSourceFile(item) { streamProvider ->
                    PureArchiveEngine.testIntegrity(
                        streamProvider = streamProvider,
                        fileName = item.name,
                        cancelFlag = cancelOpFlag,
                        onProgress = { count, bytes, name ->
                            val now = System.currentTimeMillis()
                            if (now - lastTick >= PROGRESS_THROTTLE_MS) {
                                lastTick = now
                                postProgress("Testing #$count • ${formatBytes(bytes)} • $name")
                            }
                        }
                    )
                }
            }
            finishBusyOnMain {
                if (res != null) {
                    if (res.errorCode == PureArchiveEngine.ErrorCode.ENCRYPTED_ZIP && effectivePw == null) {
                        promptArchivePasswordDialog(item, "Password Required", "Enter password to test ${item.name}")
                    } else {
                        handleOperationResult(res, item)
                    }
                }
            }
        }
    }

    private fun extractArchiveToWorkspace(item: BrowserItem, password: String? = null) {
        val effectivePw = password ?: ArchiveInspectorSheet.getSessionPassword("${item.name}:${item.sizeBytes}")
        if (!startBusy("Extracting ${item.name}…")) return
        val baseRaw = if (PureArchiveEngine.isSplitFirstPartName(item.name)) {
            item.name.substringBeforeLast('.').substringBeforeLast('.')
        } else {
            item.name.substringBeforeLast('.')
        }
        val baseName = baseRaw.ifBlank { "extracted" }.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val destDir = File(getWorkspaceDir(), baseName)
        var lastTick = 0L
        val local = item.localFile
        ioExecutor.execute {
            val avail = queryAvailableBytes()
            val res = if (local != null && isZipLikeName(item.name)) {
                runCatching {
                    PureArchiveEngine.openSeekableArchive(local).first.use { src ->
                        PureArchiveEngine.extractZipSeekable(
                            source = src,
                            destDir = destDir,
                            sink = null,
                            password = effectivePw,
                            availableSpaceBytes = avail,
                            cancelFlag = cancelOpFlag,
                            onProgress = { count, bytes, name ->
                                val now = System.currentTimeMillis()
                                if (now - lastTick >= PROGRESS_THROTTLE_MS) {
                                    lastTick = now
                                    postProgress("Extracting #$count • ${formatBytes(bytes)} • $name")
                                }
                            }
                        )
                    }
                }.getOrElse { t ->
                    PureArchiveEngine.ArchiveOperationResult(false, PureArchiveEngine.ArchiveFormat.ZIP, errorCode = PureArchiveEngine.ErrorCode.CORRUPT_ARCHIVE, message = t.message ?: t.javaClass.simpleName)
                }
            } else {
                withArchiveSourceFile(item) { streamProvider ->
                    PureArchiveEngine.extractToDirectory(
                        streamProvider = streamProvider,
                        fileName = item.name,
                        destDir = destDir,
                        availableSpaceBytes = avail,
                        cancelFlag = cancelOpFlag,
                        onProgress = { count, bytes, name ->
                            val now = System.currentTimeMillis()
                            if (now - lastTick >= PROGRESS_THROTTLE_MS) {
                                lastTick = now
                                postProgress("Extracting #$count • ${formatBytes(bytes)} • $name")
                            }
                        }
                    )
                }
            }
            finishBusyOnMain {
                if (res != null) {
                    if (res.errorCode == PureArchiveEngine.ErrorCode.ENCRYPTED_ZIP && effectivePw == null) {
                        promptArchivePasswordDialog(item, "Password Required", "Enter password to extract ${item.name}")
                        return@finishBusyOnMain
                    }
                    handleOperationResult(res, item)
                    if (res.success) {
                        setStatus("${res.message} → Workspace/${destDir.name}")
                        if (sourceMode == SourceMode.APP_STORAGE && currentFrame?.localDir == getWorkspaceDir()) {
                            refreshCurrentDirectory()
                        }
                    }
                }
            }
        }
    }

    private fun startExtractToSafTree(item: BrowserItem, treeUri: Uri, rootDocId: String) {
        if (!startBusy("Extracting to SAF folder…")) return
        var lastTick = 0L
        ioExecutor.execute {
            val dirCache = HashMap<String, Uri>()
            val rootUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
            dirCache[""] = rootUri

            val sink = object : PureArchiveEngine.ExtractionSink {
                override fun ensureDirectory(relativeSegments: List<String>) {
                    ensureSafDirPath(treeUri, dirCache, relativeSegments)
                }

                override fun openFileOutput(relativeSegments: List<String>, displayName: String): OutputStream {
                    if (!PureArchiveEngine.validatePathSegment(displayName)) {
                        throw PureArchiveEngine.ArchiveSecurityException("Invalid SAF filename: $displayName")
                    }
                    val parentUri = ensureSafDirPath(treeUri, dirCache, relativeSegments)
                    val mime = guessMimeType(displayName, "application/octet-stream")
                    val created = DocumentsContract.createDocument(activity.contentResolver, parentUri, mime, displayName)
                        ?: throw IllegalStateException("SAF provider failed to create $displayName")
                    return activity.contentResolver.openOutputStream(created)
                        ?: throw IllegalStateException("Could not open SAF output for $displayName")
                }
            }

            val res = withArchiveSourceFile(item) { streamProvider ->
                PureArchiveEngine.extractToSink(
                    streamProvider = streamProvider,
                    fileName = item.name,
                    sink = sink,
                    availableSpaceBytes = -1L,
                    cancelFlag = cancelOpFlag,
                    onProgress = { count, bytes, name ->
                        val now = System.currentTimeMillis()
                        if (now - lastTick >= PROGRESS_THROTTLE_MS) {
                            lastTick = now
                            postProgress("SAF extract #$count • ${formatBytes(bytes)} • $name")
                        }
                    }
                )
            }
            finishBusyOnMain {
                if (res != null) {
                    handleOperationResult(res, item)
                    if (res.success && sourceMode == SourceMode.SAF_TREE) {
                        refreshCurrentDirectory()
                    }
                }
            }
        }
    }

    private fun promptExtractToAdbFolder(item: BrowserItem) {
        val defaultDest = if (isCurrentAdbMode()) {
            currentFrame?.adbPath ?: LocalAdbEngine.ANDROID_DATA_ROOT
        } else {
            LocalAdbEngine.ANDROID_DATA_ROOT
        }
        showThemedInputDialog(
            title = "Extract to ADB Folder",
            message = "Enter a target path strictly inside Android/data/ or Android/obb/.",
            initialText = defaultDest,
            hint = "/storage/emulated/0/Android/data/<pkg>/files",
            monospace = true,
            positiveLabel = "Extract"
        ) { raw ->
            val confined = LocalAdbEngine.confineAndroidDataOrObbPath(raw.trim())
            if (confined == null) {
                Toast.makeText(activity, "Path must stay inside Android/data or Android/obb", Toast.LENGTH_LONG).show()
                return@showThemedInputDialog
            }
            startExtractToAdbFolder(item, confined)
        }
    }

    private fun startExtractToAdbFolder(item: BrowserItem, targetRootRaw: String) {
        val engine = transportClientProvider()
        if (engine == null || !engine.isConnected()) {
            Toast.makeText(activity, "Connect Local ADB first", Toast.LENGTH_SHORT).show()
            return
        }
        val safeRoot = LocalAdbEngine.confineAndroidDataOrObbPath(targetRootRaw) ?: return
        if (!startBusy("Extracting to ADB folder…")) return
        var lastTick = 0L
        val stageDir = getAdbStageDir()
        ioExecutor.execute {
            val ensuredDirs = HashSet<String>()
            val sink = object : PureArchiveEngine.ExtractionSink {
                override fun ensureDirectory(relativeSegments: List<String>) {
                    val destDir = buildConfinedChildPath(safeRoot, relativeSegments)
                    if (ensuredDirs.add(destDir)) {
                        val mk = engine.executeShellV2("mkdir -p ${LocalAdbEngine.shellSingleQuote(destDir)}", timeoutMs = 15_000L, cancelledFlag = cancelOpFlag)
                        if (mk.exitCode != 0 && !mk.cancelled) {
                            throw IOException("mkdir -p failed for $destDir")
                        }
                    }
                }

                override fun openFileOutput(relativeSegments: List<String>, displayName: String): OutputStream {
                    if (!PureArchiveEngine.validatePathSegment(displayName)) {
                        throw PureArchiveEngine.ArchiveSecurityException("Invalid filename: $displayName")
                    }
                    val destFile = buildConfinedChildPath(safeRoot, relativeSegments + displayName)
                    if (LocalAdbEngine.isAndroidDataOrObbRoot(destFile)) {
                        throw PureArchiveEngine.ArchiveSecurityException("Cannot overwrite Android/data or Android/obb root")
                    }
                    val tempFile = File(stageDir, "ext_${System.nanoTime()}.bin")
                    val fos = FileOutputStream(tempFile)
                    val closed = AtomicBoolean(false)
                    return object : OutputStream() {
                        override fun write(b: Int) { fos.write(b) }
                        override fun write(b: ByteArray, off: Int, len: Int) { fos.write(b, off, len) }
                        override fun flush() { fos.flush() }
                        override fun close() {
                            if (!closed.compareAndSet(false, true)) return
                            try {
                                runCatching { fos.flush() }
                                runCatching { fos.close() }
                                if (cancelOpFlag.get() || isDetached.get()) return
                                val exactSize = tempFile.length()
                                FileInputStream(tempFile).use { fis ->
                                    val copyErr = copyStreamToAdbFile(engine, fis, destFile, exactSize, displayName)
                                    if (copyErr != null) {
                                        throw IOException(copyErr)
                                    }
                                }
                            } finally {
                                runCatching { if (tempFile.exists()) tempFile.delete() }
                            }
                        }
                    }
                }
            }

            val res = withArchiveSourceFile(item) { streamProvider ->
                PureArchiveEngine.extractToSink(
                    streamProvider = streamProvider,
                    fileName = item.name,
                    sink = sink,
                    availableSpaceBytes = -1L,
                    cancelFlag = cancelOpFlag,
                    onProgress = { count, bytes, name ->
                        val now = System.currentTimeMillis()
                        if (now - lastTick >= PROGRESS_THROTTLE_MS) {
                            lastTick = now
                            postProgress("ADB extract #$count • ${formatBytes(bytes)} • $name")
                        }
                    }
                )
            }
            cleanupAdbStageDir()
            finishBusyOnMain {
                if (res != null) {
                    handleOperationResult(res, item)
                    if (res.success && isCurrentAdbMode()) refreshCurrentDirectory()
                }
            }
        }
    }

    private fun copyOutAdbToWorkspace(item: BrowserItem) {
        val engine = transportClientProvider()
        if (engine == null || !engine.isConnected()) {
            Toast.makeText(activity, "Connect Local ADB first", Toast.LENGTH_SHORT).show()
            return
        }
        val srcPath = item.adbPath?.let { LocalAdbEngine.normalizeStoragePath(it) } ?: return
        val safeName = item.name.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "adb_file" }
        val destFile = File(getWorkspaceDir(), safeName)
        if (!startBusy("Copying ${item.name} → Workspace…")) return
        ioExecutor.execute {
            val err = FileOutputStream(destFile).use { out ->
                streamAdbFileToOutput(engine, srcPath, item.sizeBytes, out, item.name)
            }
            if (err != null) {
                runCatching { if (destFile.exists()) destFile.delete() }
            }
            finishBusyOnMain {
                if (err == null) {
                    setStatus("Copied ${item.name} → Workspace/$safeName")
                    Toast.makeText(activity, "Copied to Workspace/$safeName", Toast.LENGTH_SHORT).show()
                } else {
                    setStatus(err)
                    Toast.makeText(activity, err, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun startCopyOutAdbToSaf(item: BrowserItem, treeUri: Uri, rootDocId: String) {
        val engine = transportClientProvider()
        if (engine == null || !engine.isConnected()) {
            Toast.makeText(activity, "Connect Local ADB first", Toast.LENGTH_SHORT).show()
            return
        }
        val srcPath = item.adbPath?.let { LocalAdbEngine.normalizeStoragePath(it) } ?: return
        if (!PureArchiveEngine.validatePathSegment(item.name)) {
            Toast.makeText(activity, "Unsafe filename rejected", Toast.LENGTH_SHORT).show()
            return
        }
        if (!startBusy("Copying ${item.name} → SAF…")) return
        ioExecutor.execute {
            var createdDoc: Uri? = null
            val err = try {
                val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
                val mime = guessMimeType(item.name, "application/octet-stream")
                createdDoc = DocumentsContract.createDocument(activity.contentResolver, parentUri, mime, item.name)
                    ?: throw IOException("SAF provider failed to create ${item.name}")
                val out = activity.contentResolver.openOutputStream(createdDoc)
                    ?: throw IOException("Could not open SAF output stream")
                out.use { streamAdbFileToOutput(engine, srcPath, item.sizeBytes, it, item.name) }
            } catch (t: Throwable) {
                "Copy out failed: ${t.message ?: t.javaClass.simpleName}"
            }
            if (err != null && createdDoc != null) {
                runCatching { DocumentsContract.deleteDocument(activity.contentResolver, createdDoc) }
            }
            finishBusyOnMain {
                if (err == null) {
                    setStatus("Copied ${item.name} to SAF folder")
                    Toast.makeText(activity, "Copied to SAF folder", Toast.LENGTH_SHORT).show()
                } else {
                    setStatus(err)
                    Toast.makeText(activity, err, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun promptCopyInToCurrentAdbDir() {
        val frame = currentFrame ?: return
        val destDir = frame.adbPath?.let { LocalAdbEngine.confineAndroidDataOrObbPath(it) } ?: return
        val options = listOf("Pick File via SAF…", "Pick from App Workspace…")
        showThemedListSheet(title = "Copy In to ${frame.label}", items = options) { idx ->
            if (idx == 0) {
                pendingAdbImportDestDir = destDir
                onPickSingleFileUri()
            } else {
                promptPickWorkspaceFileForAdbCopy(destDir)
            }
        }
    }

    private fun promptPickWorkspaceFileForAdbCopy(destDir: String) {
        val wsFiles = getWorkspaceDir().listFiles()?.filter { it.isFile }?.sortedBy { it.name.lowercase(Locale.ROOT) }.orEmpty()
        if (wsFiles.isEmpty()) {
            Toast.makeText(activity, "App Workspace has no files yet", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = wsFiles.map { "${it.name} (${formatBytes(it.length())})" }
        showThemedListSheet(title = "Copy from Workspace", items = labels) { which ->
            val f = wsFiles[which]
            if (!PureArchiveEngine.validatePathSegment(f.name)) return@showThemedListSheet
            val destPath = "$destDir/${f.name}"
            startCopyInStreamToAdb(f.name, f.length(), destPath) { f.inputStream() }
        }
    }

    private fun promptCopyItemToAdbFolder(item: BrowserItem) {
        showThemedInputDialog(
            title = "Copy ${item.name} to ADB",
            message = "Enter target folder inside Android/data/ or Android/obb/.",
            initialText = LocalAdbEngine.ANDROID_DATA_ROOT + "/",
            hint = "/storage/emulated/0/Android/data/<pkg>/files",
            monospace = true,
            positiveLabel = "Copy"
        ) { raw ->
            val dirRaw = raw.trim().trimEnd('/')
            if (!PureArchiveEngine.validatePathSegment(item.name)) {
                Toast.makeText(activity, "Invalid filename", Toast.LENGTH_SHORT).show()
                return@showThemedInputDialog
            }
            val destPath = LocalAdbEngine.confineAndroidDataOrObbPath("$dirRaw/${item.name}")
            if (destPath == null || LocalAdbEngine.isAndroidDataOrObbRoot(destPath)) {
                Toast.makeText(activity, "Destination must be inside Android/data/ or Android/obb/", Toast.LENGTH_LONG).show()
                return@showThemedInputDialog
            }
            startCopyInStreamToAdb(item.name, item.sizeBytes, destPath) { openItemInputStream(item) }
        }
    }

    private fun startCopyInStreamToAdb(
        label: String,
        totalBytes: Long,
        destPath: String,
        streamProvider: () -> InputStream
    ) {
        val engine = transportClientProvider()
        if (engine == null || !engine.isConnected()) {
            Toast.makeText(activity, "Connect Local ADB first", Toast.LENGTH_SHORT).show()
            return
        }
        val safeDest = LocalAdbEngine.normalizeStoragePath(destPath) ?: return
        if (LocalAdbEngine.classifyPathTier(safeDest, hasAllFilesAccess = hasAllFilesAccess()) != LocalAdbEngine.PathTier.ADB_WRITABLE ||
            LocalAdbEngine.isProtectedCriticalRoot(safeDest)
        ) {
            Toast.makeText(activity, "Blocked write to protected or read-only path", Toast.LENGTH_LONG).show()
            return
        }
        if (!startBusy("Copying $label → ADB…")) return
        ioExecutor.execute {
            val err = try {
                streamProvider().use { inp ->
                    copyStreamToAdbFile(engine, inp, safeDest, totalBytes, label)
                }
            } catch (t: Throwable) {
                runCatching { engine.executeShellV2("rm -f ${LocalAdbEngine.shellSingleQuote(safeDest)}", timeoutMs = 8_000L) }
                "Copy in failed: ${t.message ?: t.javaClass.simpleName}"
            }
            finishBusyOnMain {
                if (err == null) {
                    setStatus("Copied $label to $safeDest")
                    Toast.makeText(activity, "Copied $label", Toast.LENGTH_SHORT).show()
                    if (isCurrentAdbMode()) refreshCurrentDirectory()
                } else {
                    setStatus(err)
                    Toast.makeText(activity, err, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun streamAdbFileToOutput(
        engine: DaemonTransportClient,
        safeSrcPath: String,
        totalBytes: Long,
        out: OutputStream,
        label: String
    ): String? {
        var transferred = 0L
        var lastTick = 0L
        var writeFailure: Throwable? = null
        val errBuf = StringBuilder()
        val cmd = "cat ${LocalAdbEngine.shellSingleQuote(safeSrcPath)}"
        val res = engine.executeShellV2Raw(
            command = cmd,
            stdinStream = null,
            closeStdinWhenDone = true,
            onStdout = { chunk ->
                if (writeFailure == null && !cancelOpFlag.get()) {
                    try {
                        out.write(chunk)
                        transferred += chunk.size
                        val now = System.currentTimeMillis()
                        if (now - lastTick >= PROGRESS_THROTTLE_MS) {
                            lastTick = now
                            val totalStr = if (totalBytes > 0L) " / ${formatBytes(totalBytes)}" else ""
                            postProgress("$label • ${formatBytes(transferred)}$totalStr")
                        }
                    } catch (t: Throwable) {
                        writeFailure = t
                        cancelOpFlag.set(true)
                    }
                }
            },
            onStderr = { bytes ->
                if (errBuf.length < 300) errBuf.append(String(bytes, Charsets.UTF_8))
            },
            timeoutMs = 300_000L,
            cancelledFlag = cancelOpFlag
        )
        runCatching { out.flush() }
        return when {
            writeFailure != null -> "Write failed: ${writeFailure?.message ?: "I/O error"}"
            res.cancelled || cancelOpFlag.get() -> "Transfer canceled."
            res.timedOut -> "Transfer timed out."
            res.errorMessage != null -> "ADB error: ${res.errorMessage}"
            res.exitCode != 0 -> "Read failed: ${errBuf.toString().trim().ifBlank { "exit ${res.exitCode}" }}"
            else -> null
        }
    }

    private fun copyStreamToAdbFile(
        engine: DaemonTransportClient,
        srcStream: InputStream,
        safeDestPath: String,
        totalBytes: Long,
        label: String
    ): String? {
        val parentDir = safeDestPath.substringBeforeLast('/')
        if (parentDir.isEmpty() ||
            LocalAdbEngine.classifyPathTier(parentDir, hasAllFilesAccess = hasAllFilesAccess()) != LocalAdbEngine.PathTier.ADB_WRITABLE
        ) {
            return "Invalid or read-only destination parent directory"
        }
        val mkRes = engine.executeShellV2(
            command = "mkdir -p ${LocalAdbEngine.shellSingleQuote(parentDir)}",
            timeoutMs = 15_000L,
            cancelledFlag = cancelOpFlag
        )
        if (mkRes.exitCode != 0) {
            return "mkdir -p failed: ${mkRes.stderr.ifBlank { mkRes.stdout }.take(120)}"
        }
        var lastTick = 0L
        val errBuf = StringBuilder()
        val quotedDest = LocalAdbEngine.shellSingleQuote(safeDestPath)
        val res = engine.executeShellV2Raw(
            command = "cat > $quotedDest",
            stdinStream = srcStream,
            closeStdinWhenDone = true,
            onStderr = { bytes ->
                if (errBuf.length < 300) errBuf.append(String(bytes, Charsets.UTF_8))
            },
            onStdinProgressBytes = { sent ->
                val now = System.currentTimeMillis()
                if (now - lastTick >= PROGRESS_THROTTLE_MS) {
                    lastTick = now
                    val totalStr = if (totalBytes > 0L) " / ${formatBytes(totalBytes)}" else ""
                    postProgress("$label • ${formatBytes(sent)}$totalStr")
                }
            },
            timeoutMs = 300_000L,
            cancelledFlag = cancelOpFlag
        )
        val failed = res.cancelled || cancelOpFlag.get() || res.timedOut || res.errorMessage != null || res.exitCode != 0
        if (failed) {
            runCatching { engine.executeShellV2("rm -f $quotedDest", timeoutMs = 8_000L) }
            return when {
                res.cancelled || cancelOpFlag.get() -> "Copy canceled (partial file removed)."
                res.timedOut -> "Copy timed out (partial file removed)."
                res.errorMessage != null -> "ADB error: ${res.errorMessage} (partial file removed)."
                else -> "Write failed: ${errBuf.toString().trim().ifBlank { "exit ${res.exitCode}" }} (partial file removed)."
            }
        }
        return null
    }

    /**
     * Stages an ADB archive into cacheDir/zarchive_adb_stage/ before running PureArchiveEngine,
     * and ALWAYS deletes the temp file in finally so sensitive/large files never linger.
     */
    private fun <T> withArchiveSourceFile(item: BrowserItem, block: (streamProvider: () -> InputStream) -> T): T? {
        if (item.adbPath == null) {
            return block { openItemInputStream(item) }
        }
        val engine = transportClientProvider()
        if (engine == null || !engine.isConnected()) {
            finishBusyOnMain { Toast.makeText(activity, "Connect Local ADB first", Toast.LENGTH_SHORT).show() }
            return null
        }
        val safeSrc = LocalAdbEngine.normalizeStoragePath(item.adbPath) ?: return null
        val stageFile = File(getAdbStageDir(), "arc_${System.nanoTime()}.bin")
        return try {
            val err = FileOutputStream(stageFile).use { out ->
                streamAdbFileToOutput(engine, safeSrc, item.sizeBytes, out, item.name)
            }
            if (err != null) {
                mainHandler.post {
                    if (!isDetached.get()) {
                        setStatus(err)
                        Toast.makeText(activity, err, Toast.LENGTH_LONG).show()
                    }
                }
                return null
            }
            block { stageFile.inputStream() }
        } finally {
            runCatching { if (stageFile.exists()) stageFile.delete() }
        }
    }

    private fun stageAdbFileAndRun(item: BrowserItem, busyLabel: String, onReady: (File) -> Unit) {
        val engine = transportClientProvider()
        if (engine == null || !engine.isConnected()) {
            Toast.makeText(activity, "Connect Local ADB first", Toast.LENGTH_SHORT).show()
            return
        }
        val safeSrc = item.adbPath?.let { LocalAdbEngine.normalizeStoragePath(it) } ?: return
        if (!startBusy(busyLabel)) return
        val safeName = item.name.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "adb_item" }
        val stageFile = File(getAdbStageDir(), safeName)
        ioExecutor.execute {
            val err = FileOutputStream(stageFile).use { out ->
                streamAdbFileToOutput(engine, safeSrc, item.sizeBytes, out, item.name)
            }
            if (err != null) {
                runCatching { if (stageFile.exists()) stageFile.delete() }
            }
            finishBusyOnMain {
                if (err == null) {
                    onReady(stageFile)
                } else {
                    setStatus(err)
                    Toast.makeText(activity, err, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun ensureSafDirPath(
        treeUri: Uri,
        dirCache: HashMap<String, Uri>,
        segments: List<String>
    ): Uri {
        var currentKey = ""
        var currentUri = dirCache[""] ?: error("Missing SAF root URI in cache")
        for (seg in segments) {
            if (!PureArchiveEngine.validatePathSegment(seg)) {
                throw PureArchiveEngine.ArchiveSecurityException("Invalid SAF path segment: $seg")
            }
            val nextKey = if (currentKey.isEmpty()) seg else "$currentKey/$seg"
            val cached = dirCache[nextKey]
            if (cached != null) {
                currentUri = cached
                currentKey = nextKey
                continue
            }
            val parentDocId = DocumentsContract.getDocumentId(currentUri)
            val existing = findSafChildDir(treeUri, parentDocId, seg)
            val targetUri = existing ?: DocumentsContract.createDocument(
                activity.contentResolver,
                currentUri,
                DocumentsContract.Document.MIME_TYPE_DIR,
                seg
            ) ?: throw IllegalStateException("Could not create SAF folder: $seg")
            dirCache[nextKey] = targetUri
            currentUri = targetUri
            currentKey = nextKey
        }
        return currentUri
    }

    private fun findSafChildDir(treeUri: Uri, parentDocId: String, name: String): Uri? {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val proj = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        return runCatching {
            activity.contentResolver.query(childrenUri, proj, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val docName = c.getString(1) ?: continue
                    val mime = c.getString(2) ?: ""
                    if (docName == name && mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        val docId = c.getString(0) ?: continue
                        return@use DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                    }
                }
                null
            }
        }.getOrNull()
    }

    private fun openCompressDialog(singleOverride: List<BrowserItem>? = null) {
        val targets = (singleOverride ?: currentItems.filter { selectedIds.contains(it.id) }).filterNot { it.isSymlink }
        if (targets.isEmpty()) {
            Toast.makeText(activity, "Select one or more non-symlink items first", Toast.LENGTH_SHORT).show()
            return
        }
        val allowGzip = targets.size == 1 && !targets[0].isDirectory
        val options = mutableListOf("ZIP (.zip)", "TAR (.tar)", "TAR.GZ (.tar.gz)")
        val formats = mutableListOf(
            PureArchiveEngine.CreateFormat.ZIP,
            PureArchiveEngine.CreateFormat.TAR,
            PureArchiveEngine.CreateFormat.TAR_GZ
        )
        if (allowGzip) {
            options.add("GZIP (.gz — single file)")
            formats.add(PureArchiveEngine.CreateFormat.GZIP)
        }
        showThemedListSheet(title = "Compress ${targets.size} item(s) to…", items = options) { idx ->
            val fmt = formats[idx]
            val base = (if (targets.size == 1) targets[0].name else "ferrite_archive").replace(Regex("[^A-Za-z0-9._-]"), "_")
            val suggested = when (fmt) {
                PureArchiveEngine.CreateFormat.ZIP -> "${base}.zip"
                PureArchiveEngine.CreateFormat.TAR -> "${base}.tar"
                PureArchiveEngine.CreateFormat.TAR_GZ -> "${base}.tar.gz"
                PureArchiveEngine.CreateFormat.GZIP -> "${base}.gz"
            }
            val mime = when (fmt) {
                PureArchiveEngine.CreateFormat.ZIP -> "application/zip"
                PureArchiveEngine.CreateFormat.TAR -> "application/x-tar"
                PureArchiveEngine.CreateFormat.TAR_GZ, PureArchiveEngine.CreateFormat.GZIP -> "application/gzip"
            }
            val proceedWithPassword: (String?) -> Unit = { encPw ->
                showThemedListSheet(
                    title = "Save $suggested" + if (encPw != null) " (AES-256)" else "",
                    items = listOf("Choose SAF Location…", "Save to App Workspace")
                ) { destIdx ->
                    if (destIdx == 0) {
                        pendingCompress = PendingCompressRequest(fmt, targets, encryptPassword = encPw)
                        onPickCreateArchiveUri(mime, suggested)
                    } else {
                        val outFile = File(getWorkspaceDir(), suggested)
                        runCompressOperation(targets, fmt, outputUri = null, outputFile = outFile, encryptPassword = encPw)
                    }
                }
            }
            if (fmt == PureArchiveEngine.CreateFormat.ZIP) {
                showThemedListSheet(
                    title = "ZIP Security",
                    items = listOf("Standard ZIP (Unencrypted)", "Encrypt with WinZip AES-256…")
                ) { encIdx ->
                    if (encIdx == 0) {
                        proceedWithPassword(null)
                    } else {
                        showThemedInputDialog(
                            title = "WinZip AES-256 Password",
                            message = "Uses PBKDF2-HMAC-SHA1 (1000 iter) + AES-256 LE-CTR + HMAC-SHA1.",
                            hint = "Enter AES-256 password",
                            isPassword = true,
                            monospace = true,
                            positiveLabel = "Continue"
                        ) { pw ->
                            if (pw.isEmpty()) {
                                Toast.makeText(activity, "Password cannot be empty", Toast.LENGTH_SHORT).show()
                            } else {
                                proceedWithPassword(pw)
                            }
                        }
                    }
                }
            } else {
                proceedWithPassword(null)
            }
        }
    }

    private fun runCompressOperation(
        items: List<BrowserItem>,
        format: PureArchiveEngine.CreateFormat,
        outputUri: Uri?,
        outputFile: File?,
        encryptPassword: String? = null
    ) {
        if (!startBusy("Compressing ${items.size} item(s)…")) return
        var lastTick = 0L
        val stagedFiles = mutableListOf<File>()
        ioExecutor.execute {
            val sources = mutableListOf<PureArchiveEngine.ArchiveSourceItem>()
            val stageDir = getAdbStageDir()
            val parallelStageDir = getParallelStageDir()
            try {
                items.forEach { item -> collectArchiveSources(item, "", sources, stageDir, stagedFiles) }
                val progress: (Int, Long, String) -> Unit = { count, bytes, name ->
                    val now = System.currentTimeMillis()
                    if (now - lastTick >= PROGRESS_THROTTLE_MS) {
                        lastTick = now
                        postProgress("Packing #$count • ${formatBytes(bytes)} • $name")
                    }
                }
                val outStream: OutputStream? = when {
                    outputUri != null -> activity.contentResolver.openOutputStream(outputUri)
                    outputFile != null -> FileOutputStream(outputFile)
                    else -> null
                }
                val res = outStream?.use { out ->
                    when (format) {
                        PureArchiveEngine.CreateFormat.ZIP -> PureArchiveEngine.createZipEnhanced(
                            sources = sources,
                            outputStream = out,
                            password = encryptPassword,
                            useParallel = filesSettings.parallelismThreads > 1,
                            stageDir = parallelStageDir,
                            cancelFlag = cancelOpFlag,
                            compressionLevel = filesSettings.zipCompressionLevel,
                            maxThreads = filesSettings.parallelismThreads,
                            onProgress = progress
                        )
                        PureArchiveEngine.CreateFormat.TAR -> PureArchiveEngine.createTar(sources, out, cancelOpFlag, progress)
                        PureArchiveEngine.CreateFormat.TAR_GZ -> PureArchiveEngine.createTarGz(sources, out, cancelOpFlag, progress)
                        PureArchiveEngine.CreateFormat.GZIP -> {
                            val firstFile = sources.firstOrNull { !it.isDirectory }
                                ?: throw IOException("No file selected for GZIP")
                            PureArchiveEngine.createGzip(firstFile, out, cancelOpFlag, progress)
                        }
                    }
                } ?: PureArchiveEngine.ArchiveOperationResult(
                    success = false,
                    format = PureArchiveEngine.ArchiveFormat.ZIP,
                    errorCode = PureArchiveEngine.ErrorCode.IO_ERROR,
                    message = "Could not open output destination"
                )
                if (!res.success && outputFile != null && outputFile.exists()) {
                    runCatching { outputFile.delete() }
                } else if (res.success && outputFile != null) {
                    notifyMediaScanner(listOf(outputFile.absolutePath))
                }
                finishBusyOnMain {
                    val destNote = if (res.success && outputFile != null) " → Workspace/${outputFile.name}" else ""
                    setStatus(res.message + destNote)
                    Toast.makeText(activity, res.message + destNote, if (res.success) Toast.LENGTH_SHORT else Toast.LENGTH_LONG).show()
                    if (res.success && sourceMode == SourceMode.APP_STORAGE && currentFrame?.localDir == getWorkspaceDir()) {
                        refreshCurrentDirectory()
                    }
                }
            } catch (t: Throwable) {
                if (outputFile != null && outputFile.exists()) runCatching { outputFile.delete() }
                finishBusyOnMain {
                    val msg = "Compression error: ${t.message ?: t.javaClass.simpleName}"
                    setStatus(msg)
                    Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
                }
            } finally {
                stagedFiles.forEach { f -> runCatching { if (f.exists()) f.delete() } }
                cleanupAdbStageDir()
                cleanupParallelStageDir()
            }
        }
    }

    private fun collectArchiveSources(
        item: BrowserItem,
        parentPrefix: String,
        out: MutableList<PureArchiveEngine.ArchiveSourceItem>,
        stageDir: File,
        stagedFiles: MutableList<File>
    ) {
        if (item.isSymlink || cancelOpFlag.get()) return
        val cleanPath = if (parentPrefix.isEmpty()) item.name else "$parentPrefix/${item.name}"
        if (item.localFile != null) {
            val f = item.localFile
            if (f.isDirectory) {
                out.add(PureArchiveEngine.ArchiveSourceItem(cleanPath, true, 0L, f.lastModified()))
                f.listFiles()?.forEach { child ->
                    val childItem = BrowserItem(
                        id = child.absolutePath,
                        name = child.name,
                        isDirectory = child.isDirectory,
                        sizeBytes = if (child.isFile) child.length() else 0L,
                        lastModifiedMs = child.lastModified(),
                        mimeType = "",
                        localFile = child
                    )
                    collectArchiveSources(childItem, cleanPath, out, stageDir, stagedFiles)
                }
            } else {
                out.add(PureArchiveEngine.ArchiveSourceItem(cleanPath, false, f.length(), f.lastModified()) { f.inputStream() })
            }
        } else if (item.documentUri != null) {
            if (item.isDirectory) {
                out.add(PureArchiveEngine.ArchiveSourceItem(cleanPath, true, 0L, item.lastModifiedMs))
                val tree = currentFrame?.treeUri ?: return
                val childDocId = runCatching { DocumentsContract.getDocumentId(item.documentUri) }.getOrNull() ?: return
                loadSafChildren(tree, childDocId).forEach { child ->
                    collectArchiveSources(child, cleanPath, out, stageDir, stagedFiles)
                }
            } else {
                val uri = item.documentUri
                out.add(PureArchiveEngine.ArchiveSourceItem(cleanPath, false, item.sizeBytes, item.lastModifiedMs) {
                    activity.contentResolver.openInputStream(uri)
                        ?: throw IllegalStateException("Could not open ${item.name}")
                })
            }
        } else if (item.adbPath != null) {
            val safePath = LocalAdbEngine.normalizeStoragePath(item.adbPath) ?: return
            if (item.isDirectory) {
                out.add(PureArchiveEngine.ArchiveSourceItem(cleanPath, true, 0L, item.lastModifiedMs))
                val (children, _, _) = loadAdbChildren(safePath, tieredRootMode = true)
                children.filterNot { it.isSymlink }.forEach { child ->
                    collectArchiveSources(child, cleanPath, out, stageDir, stagedFiles)
                }
            } else {
                val engine = transportClientProvider() ?: throw IOException("Local ADB disconnected")
                val staged = File(stageDir, "cmp_${System.nanoTime()}.bin")
                stagedFiles.add(staged)
                val err = FileOutputStream(staged).use { fos ->
                    streamAdbFileToOutput(engine, safePath, item.sizeBytes, fos, item.name)
                }
                if (err != null) throw IOException(err)
                out.add(PureArchiveEngine.ArchiveSourceItem(cleanPath, false, staged.length(), item.lastModifiedMs) {
                    staged.inputStream()
                })
            }
        }
    }

    private fun openWithExternalApp(item: BrowserItem) {
        if (item.adbPath != null) {
            stageAdbFileAndRun(item, "Preparing ${item.name}…") { staged ->
                val authority = "${activity.packageName}.fileprovider"
                val uri = runCatching { FileProvider.getUriForFile(activity, authority, staged) }.getOrNull()
                if (uri != null) launchExternalViewer(uri, item) else {
                    Toast.makeText(activity, "Could not prepare shareable URI", Toast.LENGTH_SHORT).show()
                }
            }
            return
        }
        val uri = resolveReadableUri(item)
        if (uri == null) {
            Toast.makeText(activity, "Could not prepare shareable URI for this file", Toast.LENGTH_SHORT).show()
            return
        }
        launchExternalViewer(uri, item)
    }

    private fun launchExternalViewer(uri: Uri, item: BrowserItem) {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, item.mimeType.ifBlank { "*/*" })
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            activity.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(activity, "No installed app can open ${item.name}", Toast.LENGTH_LONG).show()
        } catch (t: Throwable) {
            Toast.makeText(activity, "External open failed: ${t.message ?: t.javaClass.simpleName}", Toast.LENGTH_LONG).show()
        }
    }

    private fun resolveReadableUri(item: BrowserItem): Uri? {
        if (item.documentUri != null) return item.documentUri
        val file = item.localFile ?: return null
        if (!file.exists()) return null
        val authority = "${activity.packageName}.fileprovider"
        val wsDir = getWorkspaceDir().canonicalFile
        val canonical = file.canonicalFile
        if (canonical.path.startsWith(wsDir.path + File.separator) || canonical.path == wsDir.path) {
            return runCatching { FileProvider.getUriForFile(activity, authority, canonical) }.getOrNull()
        }
        val shareDir = File(activity.cacheDir, "zarchive_share").apply { mkdirs() }
        val safeName = file.name.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val copyTarget = File(shareDir, safeName)
        return runCatching {
            file.inputStream().use { inp -> copyTarget.outputStream().use { out -> inp.copyTo(out) } }
            FileProvider.getUriForFile(activity, authority, copyTarget)
        }.getOrNull()
    }

    private fun openItemInputStream(item: BrowserItem): InputStream {
        return when {
            item.localFile != null -> item.localFile.inputStream()
            item.documentUri != null -> activity.contentResolver.openInputStream(item.documentUri)
                ?: throw IllegalStateException("Could not open ${item.name}")
            else -> throw IllegalStateException("No readable source for ${item.name}")
        }
    }

    private fun promptArchivePasswordDialog(item: BrowserItem, title: String, subtitle: String) {
        val cacheKey = "${item.name}:${item.sizeBytes}"
        showThemedInputDialog(
            title = title,
            message = subtitle,
            hint = "Archive password (cached RAM-only this session)",
            isPassword = true,
            monospace = true,
            positiveLabel = "Extract",
            neutralLabel = "Test Integrity",
            negativeLabel = "External App",
            onNeutral = { pw ->
                if (pw.isEmpty()) {
                    Toast.makeText(activity, "Password cannot be empty", Toast.LENGTH_SHORT).show()
                } else {
                    ArchiveInspectorSheet.putSessionPassword(cacheKey, pw)
                    testArchiveIntegrity(item, password = pw)
                }
            },
            onNegative = { openWithExternalApp(item) }
        ) { pw ->
            if (pw.isEmpty()) {
                Toast.makeText(activity, "Password cannot be empty", Toast.LENGTH_SHORT).show()
            } else {
                ArchiveInspectorSheet.putSessionPassword(cacheKey, pw)
                extractArchiveToWorkspace(item, password = pw)
            }
        }
    }

    private fun showZipEditMenu(item: BrowserItem) {
        val options = listOf("Add File from Workspace…", "Rename Entry…", "Delete Entry…")
        showThemedListSheet(
            title = "Edit ${item.name}",
            items = options,
            destructiveLabels = setOf("Delete Entry…")
        ) { which ->
            when (which) {
                0 -> promptZipAddWorkspaceFile(item)
                1 -> promptZipRenameOrDeleteEntry(item, isDelete = false)
                2 -> promptZipRenameOrDeleteEntry(item, isDelete = true)
            }
        }
    }

    private fun promptZipAddWorkspaceFile(zipItem: BrowserItem) {
        val ws = getWorkspaceDir()
        val files = ws.listFiles()?.filter { it.isFile }?.sortedBy { it.name.lowercase(Locale.ROOT) }.orEmpty()
        if (files.isEmpty()) {
            Toast.makeText(activity, "No files in App Workspace to add", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = files.map { "${it.name} (${formatBytes(it.length())})" }
        showThemedListSheet(title = "Add File to ${zipItem.name}", items = labels) { idx ->
            val chosen = files[idx]
            val srcItem = PureArchiveEngine.ArchiveSourceItem(
                archivePath = chosen.name,
                isDirectory = false,
                sizeBytes = chosen.length(),
                lastModifiedMs = chosen.lastModified(),
                openStream = { chosen.inputStream() }
            )
            executeAtomicZipEdit(zipItem, PureArchiveEngine.ZipEditPlan(additions = listOf(srcItem)))
        }
    }

    private fun promptZipRenameOrDeleteEntry(zipItem: BrowserItem, isDelete: Boolean) {
        if (!startBusy("Reading ${zipItem.name}…")) return
        val local = zipItem.localFile
        ioExecutor.execute {
            val entries = if (local != null) {
                runCatching {
                    PureArchiveEngine.FileSeekableSource(local).use { src ->
                        PureArchiveEngine.parseZipCentralDirectory(src).map { it.name }
                    }
                }.getOrDefault(emptyList())
            } else {
                withArchiveSourceFile(zipItem) { provider ->
                    val tmp = File(getAdbStageDir(), "cd_${System.nanoTime()}.zip")
                    try {
                        provider().use { inp -> FileOutputStream(tmp).use { out -> inp.copyTo(out) } }
                        PureArchiveEngine.FileSeekableSource(tmp).use { src ->
                            PureArchiveEngine.parseZipCentralDirectory(src).map { it.name }
                        }
                    } finally {
                        runCatching { if (tmp.exists()) tmp.delete() }
                    }
                }.orEmpty()
            }
            finishBusyOnMain {
                if (entries.isEmpty()) {
                    Toast.makeText(activity, "No entries found in ${zipItem.name}", Toast.LENGTH_SHORT).show()
                    return@finishBusyOnMain
                }
                showThemedListSheet(
                    title = if (isDelete) "Delete Entry" else "Rename Entry",
                    items = entries
                ) { idx ->
                    val targetName = entries[idx]
                    if (isDelete) {
                        showThemedConfirmDialog(
                            title = "Delete Entry?",
                            message = "Remove '$targetName' in-place without recompressing other entries?",
                            positiveLabel = "Delete",
                            isDestructive = true,
                            onPositive = {
                                executeAtomicZipEdit(zipItem, PureArchiveEngine.ZipEditPlan(deletions = setOf(targetName)))
                            }
                        )
                    } else {
                        showThemedInputDialog(
                            title = "Rename '$targetName'",
                            initialText = targetName.trimEnd('/'),
                            hint = "New archive entry path",
                            positiveLabel = "Rename"
                        ) { raw ->
                            val newPath = raw.trim()
                            if (PureArchiveEngine.normalizeArchiveRelativePath(newPath) == null) {
                                Toast.makeText(activity, "Invalid archive entry path", Toast.LENGTH_SHORT).show()
                                return@showThemedInputDialog
                            }
                            executeAtomicZipEdit(
                                zipItem,
                                PureArchiveEngine.ZipEditPlan(renames = mapOf(targetName to newPath))
                            )
                        }
                    }
                }
            }
        }
    }

    private fun executeAtomicZipEdit(zipItem: BrowserItem, plan: PureArchiveEngine.ZipEditPlan) {
        if (!startBusy("Updating ${zipItem.name} in-place…")) return
        val local = zipItem.localFile
        val adbRaw = zipItem.adbPath
        ioExecutor.execute {
            val res = when {
                local != null -> {
                    val editRes = PureArchiveEngine.editZipFileAtomic(local, plan, cancelOpFlag)
                    if (editRes.success) notifyMediaScanner(listOf(local.absolutePath))
                    editRes
                }
                adbRaw != null -> {
                    val engine = transportClientProvider()
                    val safeDest = LocalAdbEngine.normalizeStoragePath(adbRaw)
                    if (engine == null || !engine.isConnected() || safeDest == null) {
                        PureArchiveEngine.ArchiveOperationResult(false, PureArchiveEngine.ArchiveFormat.ZIP, errorCode = PureArchiveEngine.ErrorCode.IO_ERROR, message = "Local ADB disconnected")
                    } else {
                        val stageFile = File(getAdbStageDir(), "edit_${System.nanoTime()}.zip")
                        val remoteTmp = "$safeDest.ferrite_tmp"
                        try {
                            val pullErr = FileOutputStream(stageFile).use { fos ->
                                streamAdbFileToOutput(engine, safeDest, zipItem.sizeBytes, fos, zipItem.name)
                            }
                            if (pullErr != null) {
                                PureArchiveEngine.ArchiveOperationResult(false, PureArchiveEngine.ArchiveFormat.ZIP, errorCode = PureArchiveEngine.ErrorCode.IO_ERROR, message = pullErr)
                            } else {
                                val editRes = PureArchiveEngine.editZipFileAtomic(stageFile, plan, cancelOpFlag)
                                if (!editRes.success) {
                                    editRes
                                } else {
                                    val pushErr = FileInputStream(stageFile).use { fis ->
                                        copyStreamToAdbFile(engine, fis, remoteTmp, stageFile.length(), zipItem.name)
                                    }
                                    if (pushErr != null) {
                                        runCatching { engine.executeShellV2("rm -f ${LocalAdbEngine.shellSingleQuote(remoteTmp)}", timeoutMs = 8_000L) }
                                        PureArchiveEngine.ArchiveOperationResult(false, PureArchiveEngine.ArchiveFormat.ZIP, errorCode = PureArchiveEngine.ErrorCode.IO_ERROR, message = pushErr)
                                    } else {
                                        val mv = engine.executeShellV2(
                                            "mv -f ${LocalAdbEngine.shellSingleQuote(remoteTmp)} ${LocalAdbEngine.shellSingleQuote(safeDest)}",
                                            timeoutMs = 15_000L
                                        )
                                        if (mv.exitCode != 0) {
                                            runCatching { engine.executeShellV2("rm -f ${LocalAdbEngine.shellSingleQuote(remoteTmp)}", timeoutMs = 8_000L) }
                                            PureArchiveEngine.ArchiveOperationResult(false, PureArchiveEngine.ArchiveFormat.ZIP, errorCode = PureArchiveEngine.ErrorCode.IO_ERROR, message = "Atomic swap failed")
                                        } else {
                                            notifyMediaScanner(listOf(safeDest))
                                            editRes
                                        }
                                    }
                                }
                            }
                        } finally {
                            runCatching { if (stageFile.exists()) stageFile.delete() }
                        }
                    }
                }
                else -> PureArchiveEngine.ArchiveOperationResult(false, PureArchiveEngine.ArchiveFormat.ZIP, errorCode = PureArchiveEngine.ErrorCode.IO_ERROR, message = "Archive is not writable")
            }
            finishBusyOnMain {
                handleOperationResult(res, zipItem)
                if (res.success) refreshCurrentDirectory()
            }
        }
    }

    private fun handleOperationResult(res: PureArchiveEngine.ArchiveOperationResult, item: BrowserItem) {
        setStatus(res.message)
        if (res.errorCode == PureArchiveEngine.ErrorCode.ENCRYPTED_ZIP) {
            promptArchivePasswordDialog(item, "Encrypted ZIP", res.message)
            return
        }
        if (res.errorCode == PureArchiveEngine.ErrorCode.UNSUPPORTED_FORMAT) {
            showExternalFallbackDialog(
                title = "Unsupported Format",
                body = res.message,
                item = item
            )
            return
        }
        FerriteBannerHost.show(
            activity = activity,
            message = res.message,
            tone = if (res.success) FerriteBannerHost.Tone.SUCCESS else FerriteBannerHost.Tone.ERROR,
            isDark = isDark
        )
    }

    private fun showExternalFallbackDialog(title: String, body: String, item: BrowserItem) {
        showThemedConfirmDialog(
            title = title,
            message = body,
            positiveLabel = "Open with External App",
            negativeLabel = "Close",
            onPositive = { openWithExternalApp(item) }
        )
    }

    private fun promptNewFolder() {
        val frame = currentFrame ?: return
        if (frame.mode == SourceMode.APP_STORAGE && frame.localDir == null) {
            Toast.makeText(activity, "Open Internal Storage, Workspace, or a SAF folder first", Toast.LENGTH_SHORT).show()
            return
        }
        if (isCurrentRootReadOnly()) {
            Toast.makeText(activity, "Cannot create folders on a read-only system path", Toast.LENGTH_SHORT).show()
            return
        }
        if (isCurrentAdbMode() && getAdbUnavailableReason() != null) {
            Toast.makeText(activity, "Connect Local ADB first", Toast.LENGTH_SHORT).show()
            return
        }
        showThemedInputDialog(
            title = "New Folder",
            hint = "Folder name",
            positiveLabel = "Create"
        ) { raw ->
            val name = raw.trim()
            if (!PureArchiveEngine.validatePathSegment(name)) {
                Toast.makeText(activity, "Invalid folder name", Toast.LENGTH_SHORT).show()
                return@showThemedInputDialog
            }
            ioExecutor.execute {
                val createdScanPaths = mutableListOf<String>()
                val ok = runCatching {
                    when (frame.mode) {
                        SourceMode.INTERNAL_STORAGE, SourceMode.APP_STORAGE -> {
                            val dir = frame.localDir ?: return@runCatching false
                            val target = File(dir, name)
                            val made = target.mkdirs()
                            if (made) createdScanPaths.add(target.absolutePath)
                            made
                        }
                        SourceMode.SAF_TREE -> {
                            val tUri = frame.treeUri ?: return@runCatching false
                            val docId = frame.documentId ?: return@runCatching false
                            val parentUri = DocumentsContract.buildDocumentUriUsingTree(tUri, docId)
                            DocumentsContract.createDocument(activity.contentResolver, parentUri, DocumentsContract.Document.MIME_TYPE_DIR, name) != null
                        }
                        SourceMode.ADB_DATA, SourceMode.ADB_OBB, SourceMode.ADB_ROOT -> {
                            val engine = transportClientProvider() ?: return@runCatching false
                            val parent = frame.adbPath ?: return@runCatching false
                            val newPath = LocalAdbEngine.normalizeStoragePath("$parent/$name") ?: return@runCatching false
                            if (LocalAdbEngine.classifyPathTier(newPath, hasAllFilesAccess = hasAllFilesAccess()) != LocalAdbEngine.PathTier.ADB_WRITABLE ||
                                LocalAdbEngine.isProtectedCriticalRoot(newPath)
                            ) return@runCatching false
                            val res = engine.executeShellV2("mkdir -p ${LocalAdbEngine.shellSingleQuote(newPath)}", timeoutMs = 15_000L)
                            if (res.exitCode == 0) {
                                createdScanPaths.add(newPath)
                                true
                            } else false
                        }
                    }
                }.getOrDefault(false)
                if (createdScanPaths.isNotEmpty()) notifyMediaScanner(createdScanPaths)
                mainHandler.post {
                    if (!isDetached.get()) {
                        Toast.makeText(activity, if (ok) "Folder created" else "Could not create folder", Toast.LENGTH_SHORT).show()
                        refreshCurrentDirectory()
                    }
                }
            }
        }
    }

    private fun promptRenameItem(item: BrowserItem) {
        val rawPath = item.adbPath ?: item.localFile?.absolutePath
        if (rawPath != null && (LocalAdbEngine.isProtectedCriticalRoot(rawPath) || !LocalAdbEngine.canDeleteOrRenameTieredPath(rawPath))) {
            Toast.makeText(activity, "Blocked: cannot rename protected or read-only path", Toast.LENGTH_LONG).show()
            return
        }
        showThemedInputDialog(
            title = "Rename",
            initialText = item.name,
            hint = "New name",
            positiveLabel = "Rename"
        ) { raw ->
            val newName = raw.trim()
            if (!PureArchiveEngine.validatePathSegment(newName)) {
                Toast.makeText(activity, "Invalid name", Toast.LENGTH_SHORT).show()
                return@showThemedInputDialog
            }
            ioExecutor.execute {
                val scanPaths = mutableListOf<String>()
                val ok = runCatching {
                    when {
                        item.localFile != null -> {
                            val dest = File(item.localFile.parentFile, newName)
                            val renamed = item.localFile.renameTo(dest)
                            if (renamed) {
                                scanPaths.add(item.localFile.absolutePath)
                                scanPaths.add(dest.absolutePath)
                            }
                            renamed
                        }
                        item.documentUri != null -> DocumentsContract.renameDocument(activity.contentResolver, item.documentUri, newName) != null
                        item.adbPath != null -> {
                            val engine = transportClientProvider() ?: return@runCatching false
                            if (!LocalAdbEngine.canDeleteOrRenameTieredPath(item.adbPath)) return@runCatching false
                            val parent = item.adbPath.substringBeforeLast('/')
                            val dest = LocalAdbEngine.normalizeStoragePath("$parent/$newName") ?: return@runCatching false
                            if (!LocalAdbEngine.canDeleteOrRenameTieredPath(dest)) return@runCatching false
                            val res = engine.executeShellV2(
                                "mv ${LocalAdbEngine.shellSingleQuote(item.adbPath)} ${LocalAdbEngine.shellSingleQuote(dest)}",
                                timeoutMs = 15_000L
                            )
                            if (res.exitCode == 0) {
                                scanPaths.add(item.adbPath)
                                scanPaths.add(dest)
                                true
                            } else false
                        }
                        else -> false
                    }
                }.getOrDefault(false)
                if (scanPaths.isNotEmpty()) notifyMediaScanner(scanPaths)
                mainHandler.post {
                    if (!isDetached.get()) {
                        Toast.makeText(activity, if (ok) "Renamed" else "Rename failed", Toast.LENGTH_SHORT).show()
                        refreshCurrentDirectory()
                    }
                }
            }
        }
    }

    private fun confirmDeleteSelected() {
        val targets = currentItems.filter { selectedIds.contains(it.id) }
        if (targets.isEmpty()) return
        confirmDeleteItems(targets)
    }

    private fun confirmDeleteItems(targets: List<BrowserItem>) {
        // Guard #1: hard-block deleting ANY of the 8 protected critical roots or read-only paths.
        val blockedRoot = targets.any { item ->
            val p = item.adbPath ?: item.localFile?.absolutePath
            p != null && (LocalAdbEngine.isProtectedCriticalRoot(p) || !LocalAdbEngine.canDeleteOrRenameTieredPath(p))
        }
        if (blockedRoot) {
            Toast.makeText(activity, "Blocked: cannot delete protected root or read-only system path", Toast.LENGTH_LONG).show()
            return
        }
        val safeTargets = targets.filterNot { it.isSymlink }
        if (safeTargets.isEmpty()) {
            Toast.makeText(activity, "No deletable items selected", Toast.LENGTH_SHORT).show()
            return
        }
        showThemedConfirmDialog(
            title = "Delete ${safeTargets.size} item(s)?",
            message = "This action cannot be undone.",
            positiveLabel = "Delete",
            isDestructive = true,
            onPositive = {
                ioExecutor.execute {
                    var deleted = 0
                    val scanPaths = mutableListOf<String>()
                    safeTargets.forEach { item ->
                        val ok = runCatching {
                            when {
                                item.localFile != null -> {
                                    val p = item.localFile.absolutePath
                                    if (LocalAdbEngine.isProtectedCriticalRoot(p)) return@runCatching false
                                    val res = item.localFile.deleteRecursively()
                                    if (res) scanPaths.add(p)
                                    res
                                }
                                item.documentUri != null -> DocumentsContract.deleteDocument(activity.contentResolver, item.documentUri)
                                item.adbPath != null -> {
                                    val engine = transportClientProvider() ?: return@runCatching false
                                    if (!LocalAdbEngine.canDeleteOrRenameTieredPath(item.adbPath)) return@runCatching false
                                    val res = engine.executeShellV2(
                                        "rm -rf ${LocalAdbEngine.shellSingleQuote(item.adbPath)}",
                                        timeoutMs = 30_000L
                                    )
                                    if (res.exitCode == 0) {
                                        scanPaths.add(item.adbPath)
                                        true
                                    } else false
                                }
                                else -> false
                            }
                        }.getOrDefault(false)
                        if (ok) deleted++
                    }
                    if (scanPaths.isNotEmpty()) notifyMediaScanner(scanPaths)
                    mainHandler.post {
                        if (!isDetached.get()) {
                            selectedIds.clear()
                            FerriteBannerHost.show(
                                activity = activity,
                                message = "Deleted $deleted/${safeTargets.size} item(s)",
                                tone = if (deleted > 0) FerriteBannerHost.Tone.SUCCESS else FerriteBannerHost.Tone.WARNING,
                                isDark = isDark
                            )
                            refreshCurrentDirectory()
                        }
                    }
                }
            }
        )
    }

    private fun toggleSelectAll() {
        val selectable = getFilteredItems().filterNot { it.isSymlink }
        if (selectedIds.size == selectable.size && selectable.isNotEmpty()) {
            selectedIds.clear()
        } else {
            selectedIds.clear()
            selectedIds.addAll(selectable.map { it.id })
        }
        renderFileRows()
        updateActionStates()
        applyTheme(isDark)
    }

    private fun sortItems(items: List<BrowserItem>): List<BrowserItem> {
        val comp = Comparator<BrowserItem> { a, b ->
            if (a.isDirectory != b.isDirectory) return@Comparator if (a.isDirectory) -1 else 1
            val raw = when (sortField) {
                SortField.NAME -> a.name.lowercase(Locale.ROOT).compareTo(b.name.lowercase(Locale.ROOT))
                SortField.SIZE -> a.sizeBytes.compareTo(b.sizeBytes)
                SortField.DATE -> a.lastModifiedMs.compareTo(b.lastModifiedMs)
                SortField.TYPE -> a.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                    .compareTo(b.name.substringAfterLast('.', "").lowercase(Locale.ROOT))
                    .let { if (it != 0) it else a.name.lowercase(Locale.ROOT).compareTo(b.name.lowercase(Locale.ROOT)) }
            }
            if (sortAscending) raw else -raw
        }
        return items.sortedWith(comp)
    }

    private fun startBusy(status: String): Boolean {
        if (!isBusy.compareAndSet(false, true)) {
            Toast.makeText(activity, "Wait for current file operation to finish", Toast.LENGTH_SHORT).show()
            return false
        }
        cancelOpFlag.set(false)
        queuePauseFlag.set(false)
        queueSkipFlag.set(false)
        queueOverwriteAllFlag.set(false)
        opStartedAtMs = System.currentTimeMillis()
        btnPauseProgress.text = "Pause"
        btnOverwriteAllProgress.text = "Overwrite All"
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        progressContainer.visibility = View.VISIBLE
        progressBar.isIndeterminate = true
        tvProgressText.text = status
        setStatus(status)
        updateActionStates()
        return true
    }

    private fun waitIfPausedAndCheckCancel(): Boolean {
        while (queuePauseFlag.get() && !cancelOpFlag.get() && !isDetached.get()) {
            try { Thread.sleep(100L) } catch (_: InterruptedException) { break }
        }
        return cancelOpFlag.get() || isDetached.get()
    }

    private fun postProgress(text: String) {
        mainHandler.post {
            if (!isDetached.get() && isBusy.get()) {
                tvProgressText.text = text
            }
        }
    }

    private fun finishBusyOnMain(after: () -> Unit) {
        mainHandler.post {
            isBusy.set(false)
            clearKeepScreenOn()
            progressContainer.visibility = View.GONE
            if (!isDetached.get()) {
                updateActionStates()
                after()
            }
        }
    }

    private fun clearKeepScreenOn() {
        runCatching { activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    private fun isCurrentSafWritable(): Boolean {
        val frame = currentFrame ?: return false
        val tree = frame.treeUri ?: return false
        val hasWritePerm = activity.contentResolver.persistedUriPermissions.any {
            it.uri == tree && it.isWritePermission
        }
        if (!hasWritePerm) return false
        val docId = frame.documentId ?: return true
        return runCatching {
            val docUri = DocumentsContract.buildDocumentUriUsingTree(tree, docId)
            activity.contentResolver.query(
                docUri,
                arrayOf(DocumentsContract.Document.COLUMN_FLAGS),
                null, null, null
            )?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) {
                    (c.getInt(0) and DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE) != 0
                } else {
                    true
                }
            } ?: true
        }.getOrDefault(hasWritePerm)
    }

    private fun updateActionStates() {
        val busy = isBusy.get()
        val frame = currentFrame
        val atRootMenu = sourceMode == SourceMode.APP_STORAGE && frame?.localDir == null
        val adbReady = isAdbConnected()
        val hasAll = hasAllFilesAccess()
        val adbBlocked = lastAdbGateMessage != null && (isCurrentAdbMode() || !hasAll)
        val allFilesBlocked = sourceMode == SourceMode.INTERNAL_STORAGE && lastAllFilesGateMessage != null
        val readOnly = isCurrentRootReadOnly()
        val navBlocked = adbBlocked || allFilesBlocked
        multiSelectBar.visibility = if (multiSelectMode || selectedIds.isNotEmpty()) View.VISIBLE else View.GONE
        val hasSel = selectedIds.isNotEmpty()
        btnSelectAll.isEnabled = !busy && !atRootMenu && !navBlocked
        val selectableCount = getFilteredItems().count { !it.isSymlink }
        btnSelectAll.text = if (selectedIds.size == selectableCount && selectableCount > 0) "None" else "All"
        btnCompressSelected.isEnabled = !busy && hasSel
        btnCopySelected.isEnabled = !busy && hasSel && !atRootMenu
        btnCutSelected.isEnabled = !busy && hasSel && !atRootMenu && !readOnly
        btnDeleteSelected.isEnabled = !busy && hasSel && !readOnly
        btnClipboardPaste.isEnabled = !busy && !atRootMenu && !navBlocked && !readOnly && clipboardEntry != null
        btnClipboardCancel.isEnabled = !busy

        val dirPathForWrite: String? = when {
            frame == null || atRootMenu -> null
            frame.mode == SourceMode.SAF_TREE -> frame.treeUri?.toString()
            frame.mode == SourceMode.APP_STORAGE -> frame.localDir?.absolutePath
            else -> getCurrentDirectoryPath()
        }
        val canWrite = !navBlocked && canWriteCurrentDir(
            path = dirPathForWrite,
            hasAllFilesAccess = hasAll || (frame?.mode == SourceMode.APP_STORAGE && frame.localDir != null),
            adbConnected = adbReady,
            isRootReadOnly = readOnly,
            isRestricted0711 = dirPathForWrite != null && isRestricted0711Parent(dirPathForWrite),
            isSafWritable = frame?.mode == SourceMode.SAF_TREE && isCurrentSafWritable()
        )
        fabCreate.visibility = if (canWrite && filesSettings.showFab) View.VISIBLE else View.GONE
        fabCreate.isEnabled = canWrite && !busy && filesSettings.showFab
        fabCreate.alpha = when {
            !fabCreate.isEnabled -> 0.45f
            filesSettings.semiTransparentFab -> 0.86f
            else -> 1f
        }
    }

    private fun updateHeaderText() {
        if (!uiBuilt) return
        val frame = currentFrame
        when {
            frame == null -> {
                tvHeaderTitle.text = "Internal Storage"
                tvHeaderParent.text = "Storage ▾"
            }
            frame.mode == SourceMode.APP_STORAGE && frame.localDir == null -> {
                tvHeaderTitle.text = "App Storage"
                tvHeaderParent.text = "Internal sandbox ▾"
            }
            frame.mode == SourceMode.SAF_TREE -> {
                tvHeaderTitle.text = frame.label
                tvHeaderParent.text = "SAF folder ▾"
            }
            else -> {
                val p = getCurrentDirectoryPath() ?: LocalAdbEngine.INTERNAL_STORAGE_ROOT
                tvHeaderTitle.text = formatRootDisplayLabel(p)
                tvHeaderParent.text = formatParentBreadcrumb(p) + " ▾"
            }
        }
    }

    private fun loadViewSortPrefs() {
        val legacyView = prefs.getString(PREF_VIEW_MODE, null)
        val legacySort = prefs.getString(PREF_SORT_FIELD, null)
        val legacyAsc = if (prefs.contains(PREF_SORT_ASC)) prefs.getBoolean(PREF_SORT_ASC, true) else null
        val legacyHidden = if (prefs.contains(PREF_SHOW_HIDDEN)) prefs.getBoolean(PREF_SHOW_HIDDEN, false) else null

        val rawMap = mutableMapOf<String, String>()
        filesSettingsPrefs.all.forEach { (k, v) -> if (v != null) rawMap[k] = v.toString() }
        filesSettings = FilesSettingsConfig.fromMap(
            map = rawMap,
            legacyViewMode = legacyView,
            legacySortField = legacySort,
            legacySortAsc = legacyAsc,
            legacyShowHidden = legacyHidden,
            availableCores = Runtime.getRuntime().availableProcessors()
        )
        viewMode = when (filesSettings.listMode) {
            FilesSettingsConfig.ListModeOption.DETAILED -> ViewMode.DETAILED
            FilesSettingsConfig.ListModeOption.COMPACT -> ViewMode.COMPACT
            FilesSettingsConfig.ListModeOption.GRID -> ViewMode.GRID
        }
        sortField = when (filesSettings.sortBy) {
            FilesSettingsConfig.SortOption.NAME -> SortField.NAME
            FilesSettingsConfig.SortOption.SIZE -> SortField.SIZE
            FilesSettingsConfig.SortOption.DATE -> SortField.DATE
            FilesSettingsConfig.SortOption.TYPE -> SortField.TYPE
        }
        sortAscending = filesSettings.sortAscending
        showHidden = filesSettings.showHiddenFiles
    }

    private fun saveViewSortPrefs() {
        filesSettings = filesSettings.copy(
            listMode = when (viewMode) {
                ViewMode.DETAILED -> FilesSettingsConfig.ListModeOption.DETAILED
                ViewMode.COMPACT -> FilesSettingsConfig.ListModeOption.COMPACT
                ViewMode.GRID -> FilesSettingsConfig.ListModeOption.GRID
            },
            sortBy = when (sortField) {
                SortField.NAME -> FilesSettingsConfig.SortOption.NAME
                SortField.SIZE -> FilesSettingsConfig.SortOption.SIZE
                SortField.DATE -> FilesSettingsConfig.SortOption.DATE
                SortField.TYPE -> FilesSettingsConfig.SortOption.TYPE
            },
            sortAscending = sortAscending,
            showHiddenFiles = showHidden
        )
        persistFilesSettings()
        prefs.edit()
            .putString(PREF_VIEW_MODE, viewMode.name)
            .putBoolean(PREF_SHOW_HIDDEN, showHidden)
            .putString(PREF_SORT_FIELD, sortField.name)
            .putBoolean(PREF_SORT_ASC, sortAscending)
            .apply()
    }

    private fun persistFilesSettings() {
        val editor = filesSettingsPrefs.edit()
        filesSettings.toMap().forEach { (k, v) -> editor.putString(k, v) }
        editor.apply()
    }

    private fun makeItemBadgeWithThumbnail(item: BrowserItem, compact: Boolean, sizeDp: Int): View {
        val localFile = item.localFile
        if (!item.isDirectory && !item.isSymlink && localFile != null) {
            val kind = FilesThumbnailLoader.classifyKind(item.name, filesSettings)
            if (kind != null) {
                val frame = FrameLayout(activity)
                val badge = makeItemBadgeView(item, compact)
                frame.addView(badge, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                val iv = ImageView(activity).apply {
                    clipToOutline = true
                }
                frame.addView(iv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                FilesThumbnailLoader.bindThumbnail(
                    context = activity,
                    imageView = iv,
                    file = localFile,
                    kind = kind,
                    squareCrop = filesSettings.squareThumbnails,
                    targetPx = dp(sizeDp).coerceIn(64, 160)
                )
                return frame
            }
        }
        return makeItemBadgeView(item, compact)
    }

    private fun makeGearIconDrawable(tintColor: Int): android.graphics.drawable.Drawable =
        object : android.graphics.drawable.Drawable() {
            private val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                style = android.graphics.Paint.Style.STROKE
                color = tintColor
                strokeCap = android.graphics.Paint.Cap.ROUND
            }
            override fun draw(canvas: android.graphics.Canvas) {
                val s = minOf(bounds.width(), bounds.height()).toFloat()
                if (s <= 2f) return
                val cx = bounds.exactCenterX(); val cy = bounds.exactCenterY()
                p.strokeWidth = (s * 0.10f).coerceAtLeast(1.4f)
                canvas.drawCircle(cx, cy, s * 0.16f, p)
                for (i in 0 until 8) {
                    val a = Math.toRadians(i * 45.0)
                    canvas.drawLine(
                        cx + (Math.cos(a) * s * 0.24f).toFloat(),
                        cy + (Math.sin(a) * s * 0.24f).toFloat(),
                        cx + (Math.cos(a) * s * 0.36f).toFloat(),
                        cy + (Math.sin(a) * s * 0.36f).toFloat(),
                        p
                    )
                }
            }
            override fun setAlpha(alpha: Int) { p.alpha = alpha; invalidateSelf() }
            override fun setColorFilter(cf: android.graphics.ColorFilter?) { p.colorFilter = cf; invalidateSelf() }
            @Deprecated("Deprecated in Java") override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
        }

    private fun showFilesSettingsSheet(initialCategory: String? = null) {
        if (!isActivitySafe()) return
        var activeCat: String? = initialCategory
        var confirmReset = false
        val (dialog, body, footer, repaintShell) = createBottomSheetShell(
            title = "Files Settings",
            subtitle = "5 working categories · live updates"
        )

        fun renderCategoryContent() {
            body.removeAllViews()
            footer.removeAllViews()
            val textPrimary = Color.parseColor(if (isDark) "#F2F2F5" else "#0F172A")
            val textMuted = Color.parseColor(if (isDark) "#8A8A98" else "#475569")
            val cardBg = if (isDark) "#16161D" else "#F1F5F9"
            val cardStroke = if (isDark) "#262D40" else "#CBD5E1"

            fun addActionRow(title: String, value: String, onTap: () -> Unit) {
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(52)
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    background = makeRoundedBg(cardBg, cardStroke, 10f)
                    isClickable = true; isFocusable = true
                    setOnClickListener { onTap() }
                }
                val col = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                col.addView(TextView(activity).apply {
                    text = title; setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f); setTextColor(textPrimary)
                })
                if (value.isNotEmpty()) {
                    col.addView(TextView(activity).apply {
                        text = value; setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        typeface = Typeface.MONOSPACE; fontFeatureSettings = "tnum"; setTextColor(textMuted)
                    })
                }
                row.addView(col)
                row.addView(TextView(activity).apply { text = "›"; setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f); setTextColor(textMuted) })
                body.addView(row, matchWrap(bottom = dp(6)))
            }

            fun addToggleRow(title: String, desc: String, checked: Boolean, onChange: (Boolean) -> Unit) {
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(50)
                    setPadding(dp(12), dp(6), dp(12), dp(6))
                    background = makeRoundedBg(cardBg, cardStroke, 10f)
                }
                val col = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                col.addView(TextView(activity).apply { text = title; setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f); setTextColor(textPrimary) })
                if (desc.isNotEmpty()) {
                    col.addView(TextView(activity).apply { text = desc; setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f); setTextColor(textMuted) })
                }
                val cb = CheckBox(activity).apply {
                    isChecked = checked
                    setOnCheckedChangeListener { _, isChecked -> onChange(isChecked) }
                }
                row.addView(col); row.addView(cb)
                row.setOnClickListener { cb.isChecked = !cb.isChecked }
                body.addView(row, matchWrap(bottom = dp(6)))
            }

            fun updateCfg(next: FilesSettingsConfig) {
                filesSettings = next.sanitized(Runtime.getRuntime().availableProcessors())
                persistFilesSettings()
                viewMode = when (filesSettings.listMode) {
                    FilesSettingsConfig.ListModeOption.DETAILED -> ViewMode.DETAILED
                    FilesSettingsConfig.ListModeOption.COMPACT -> ViewMode.COMPACT
                    FilesSettingsConfig.ListModeOption.GRID -> ViewMode.GRID
                }
                sortField = when (filesSettings.sortBy) {
                    FilesSettingsConfig.SortOption.NAME -> SortField.NAME
                    FilesSettingsConfig.SortOption.SIZE -> SortField.SIZE
                    FilesSettingsConfig.SortOption.DATE -> SortField.DATE
                    FilesSettingsConfig.SortOption.TYPE -> SortField.TYPE
                }
                sortAscending = filesSettings.sortAscending
                showHidden = filesSettings.showHiddenFiles
                applyTheme(isDark)
                updateActionStates()
                renderCategoryContent()
            }

            if (activeCat == null) {
                addActionRow("General", "${filesSettings.homeFolder} · ${filesSettings.archiveOpenAction.label}") { activeCat = "General"; renderCategoryContent() }
                addActionRow("Interface", "${filesSettings.headerAccent.label} · ${filesSettings.listItemSize.label} · FAB ${if (filesSettings.showFab) "ON" else "OFF"}") { activeCat = "Interface"; renderCategoryContent() }
                addActionRow("File list", "${filesSettings.listMode.label} · Sort ${filesSettings.sortBy.label} · Hidden ${if (filesSettings.showHiddenFiles) "ON" else "OFF"}") { activeCat = "File list"; renderCategoryContent() }
                addActionRow("Compression", "ZIP ${FilesSettingsConfig.zipLevelLabel(filesSettings.zipCompressionLevel)} · ${filesSettings.zipCharset} · ${filesSettings.parallelismThreads}T") { activeCat = "Compression"; renderCategoryContent() }
                addActionRow("Elevated Access", "${filesSettings.elevatedMode.label} · Android/data ${if (filesSettings.useElevatedForDataObb) "ON" else "OFF"}") { activeCat = "Elevated Access"; renderCategoryContent() }

                if (!confirmReset) {
                    addActionRow("Reset Files Settings", "Restore all 5 categories to defaults") {
                        confirmReset = true; renderCategoryContent()
                    }
                } else {
                    val warn = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                        background = makeRoundedBg(if (isDark) "#221810" else "#FEF3C7", "#F59E0B", 10f)
                    }
                    warn.addView(TextView(activity).apply {
                        text = "Reset all Files settings to defaults?"
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                        setTextColor(Color.parseColor(if (isDark) "#FDE68A" else "#92400E"))
                    })
                    val btns = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8), 0, 0) }
                    btns.addView(Button(activity).apply {
                        text = "Cancel"; isAllCaps = false
                        setOnClickListener { confirmReset = false; renderCategoryContent() }
                    })
                    btns.addView(Button(activity).apply {
                        text = "Confirm Reset"; isAllCaps = false
                        setOnClickListener {
                            confirmReset = false
                            FilesThumbnailLoader.clearCache()
                            updateCfg(FilesSettingsConfig())
                            Toast.makeText(activity, "Files settings reset", Toast.LENGTH_SHORT).show()
                        }
                    })
                    warn.addView(btns)
                    body.addView(warn, matchWrap(bottom = dp(6)))
                }
            } else {
                val catTitle = activeCat ?: ""
                addActionRow("← Back to Categories", catTitle) { activeCat = null; renderCategoryContent() }
                when (activeCat) {
                    "General" -> {
                        val homeEt = EditText(activity).apply { setText(filesSettings.homeFolder); hint = "/storage/emulated/0"; setTextColor(textPrimary) }
                        body.addView(homeEt, matchWrap(bottom = dp(4)))
                        addActionRow("Save Home Folder", "Current: ${filesSettings.homeFolder}") {
                            val clean = FilesSettingsConfig.sanitizeFolderPath(homeEt.text.toString())
                            if (clean == null) Toast.makeText(activity, "Invalid absolute path (no ..)", Toast.LENGTH_SHORT).show()
                            else updateCfg(filesSettings.copy(homeFolder = clean))
                        }
                        addActionRow("Archive opening action", filesSettings.archiveOpenAction.label) {
                            val vs = FilesSettingsConfig.ArchiveOpenAction.values()
                            updateCfg(filesSettings.copy(archiveOpenAction = vs[(filesSettings.archiveOpenAction.ordinal + 1) % vs.size]))
                        }
                        addActionRow("External archive opening", filesSettings.externalArchiveOpenAction.label) {
                            val vs = FilesSettingsConfig.ExternalArchiveAction.values()
                            updateCfg(filesSettings.copy(externalArchiveOpenAction = vs[(filesSettings.externalArchiveOpenAction.ordinal + 1) % vs.size]))
                        }
                        addActionRow("File opening action", filesSettings.fileOpenAction.label) {
                            val vs = FilesSettingsConfig.FileOpenAction.values()
                            updateCfg(filesSettings.copy(fileOpenAction = vs[(filesSettings.fileOpenAction.ordinal + 1) % vs.size]))
                        }
                        addToggleRow("Abort confirmation", "Confirm before canceling active jobs", filesSettings.confirmAbort) { updateCfg(filesSettings.copy(confirmAbort = it)) }
                        addToggleRow("Overwrite confirmation", "Confirm before replacing existing files", filesSettings.confirmOverwrite) { updateCfg(filesSettings.copy(confirmOverwrite = it)) }
                        addActionRow("Back button action", filesSettings.backButtonAction.label) {
                            val vs = FilesSettingsConfig.BackAction.values()
                            updateCfg(filesSettings.copy(backButtonAction = vs[(filesSettings.backButtonAction.ordinal + 1) % vs.size]))
                        }
                        addToggleRow("Delete after compression", "Remove source files after verified archive", filesSettings.deleteAfterCompression) { updateCfg(filesSettings.copy(deleteAfterCompression = it)) }
                        addToggleRow("Interactive paste", "Keep confirmation bar visible during copy/move", filesSettings.interactivePaste) { updateCfg(filesSettings.copy(interactivePaste = it)) }
                        addToggleRow("Store new archives in folder", filesSettings.customArchiveFolder, filesSettings.useCustomArchiveFolder) { updateCfg(filesSettings.copy(useCustomArchiveFolder = it)) }
                    }
                    "Interface" -> {
                        addActionRow("Files header accent", filesSettings.headerAccent.label) {
                            val vs = FilesSettingsConfig.HeaderAccent.values()
                            updateCfg(filesSettings.copy(headerAccent = vs[(filesSettings.headerAccent.ordinal + 1) % vs.size]))
                        }
                        addActionRow("Folder icon color", filesSettings.folderIconColor.label) {
                            val vs = FilesSettingsConfig.FolderColor.values()
                            updateCfg(filesSettings.copy(folderIconColor = vs[(filesSettings.folderIconColor.ordinal + 1) % vs.size]))
                        }
                        addActionRow("List item size", filesSettings.listItemSize.label) {
                            val vs = FilesSettingsConfig.ItemSize.values()
                            updateCfg(filesSettings.copy(listItemSize = vs[(filesSettings.listItemSize.ordinal + 1) % vs.size]))
                        }
                        addActionRow("Font size", filesSettings.fontSize.label) {
                            val vs = FilesSettingsConfig.FontScale.values()
                            updateCfg(filesSettings.copy(fontSize = vs[(filesSettings.fontSize.ordinal + 1) % vs.size]))
                        }
                        addToggleRow("Floating action button", "Show bottom-right + create button", filesSettings.showFab) { updateCfg(filesSettings.copy(showFab = it)) }
                        addToggleRow("Semi-transparent FAB", "Subtle translucent button while browsing", filesSettings.semiTransparentFab) { updateCfg(filesSettings.copy(semiTransparentFab = it)) }
                        addToggleRow("Animations", "Short fade transitions", filesSettings.animationsEnabled) { updateCfg(filesSettings.copy(animationsEnabled = it)) }
                        addToggleRow("Fast scrolling thumb", "Quick-scroll indicator on long lists", filesSettings.fastScrollThumb) { updateCfg(filesSettings.copy(fastScrollThumb = it)) }
                    }
                    "File list" -> {
                        addActionRow("Sort files by", filesSettings.sortBy.label) {
                            val vs = FilesSettingsConfig.SortOption.values()
                            updateCfg(filesSettings.copy(sortBy = vs[(filesSettings.sortBy.ordinal + 1) % vs.size]))
                        }
                        addToggleRow("Ascending order", if (filesSettings.sortAscending) "A -> Z / smallest first" else "Z -> A / largest first", filesSettings.sortAscending) { updateCfg(filesSettings.copy(sortAscending = it)) }
                        addToggleRow("Show '..' parent row", "Display clickable parent navigation row", filesSettings.showParentRow) { updateCfg(filesSettings.copy(showParentRow = it)) }
                        addToggleRow("Show hidden files", "Include dotfiles starting with '.'", filesSettings.showHiddenFiles) { updateCfg(filesSettings.copy(showHiddenFiles = it)) }
                        addActionRow("List mode", filesSettings.listMode.label) {
                            val vs = FilesSettingsConfig.ListModeOption.values()
                            updateCfg(filesSettings.copy(listMode = vs[(filesSettings.listMode.ordinal + 1) % vs.size]))
                        }
                        addToggleRow("Show size", "Display file byte sizes", filesSettings.showSize) { updateCfg(filesSettings.copy(showSize = it)) }
                        addToggleRow("Show date", "Display modified date", filesSettings.showDate) { updateCfg(filesSettings.copy(showDate = it)) }
                        addToggleRow("Show time", "Display modified clock time", filesSettings.showTime) { updateCfg(filesSettings.copy(showTime = it)) }
                        addToggleRow("Image thumbnails", "Downsampled async image previews", filesSettings.thumbImages) { updateCfg(filesSettings.copy(thumbImages = it)) }
                        addToggleRow("Video thumbnails", "Async frame preview via MediaMetadataRetriever", filesSettings.thumbVideos) { updateCfg(filesSettings.copy(thumbVideos = it)) }
                        addToggleRow("Album art", "Embedded cover art for audio files", filesSettings.thumbAlbumArt) { updateCfg(filesSettings.copy(thumbAlbumArt = it)) }
                        addToggleRow("PDF thumbnails (opt-in)", "Caution: uses PdfRenderer on first page", filesSettings.thumbPdf) { updateCfg(filesSettings.copy(thumbPdf = it)) }
                        addToggleRow("APK file icons", "Real package icons cached in memory", filesSettings.thumbApkIcons) { updateCfg(filesSettings.copy(thumbApkIcons = it)) }
                        addToggleRow("Square thumbnails", "Center-crop thumbnails into crisp squares", filesSettings.squareThumbnails) { updateCfg(filesSettings.copy(squareThumbnails = it)) }
                    }
                    "Compression" -> {
                        addToggleRow("Direct open from archives", "Stream small files directly without saving copy", filesSettings.directOpenFromArchive) { updateCfg(filesSettings.copy(directOpenFromArchive = it)) }
                        addActionRow("ZIP compression level", FilesSettingsConfig.zipLevelLabel(filesSettings.zipCompressionLevel)) {
                            val lvls = FilesSettingsConfig.ALLOWED_ZIP_LEVELS
                            val idx = lvls.indexOf(filesSettings.zipCompressionLevel).let { if (it < 0) 2 else it }
                            updateCfg(filesSettings.copy(zipCompressionLevel = lvls[(idx + 1) % lvls.size]))
                        }
                        addActionRow("Character encoding", filesSettings.zipCharset) {
                            val cs = FilesSettingsConfig.ALLOWED_CHARSETS
                            val idx = cs.indexOf(filesSettings.zipCharset).let { if (it < 0) 0 else it }
                            updateCfg(filesSettings.copy(zipCharset = cs[(idx + 1) % cs.size]))
                        }
                        addActionRow("Parallelism (worker threads)", "${filesSettings.parallelismThreads} thread(s)") {
                            val maxT = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
                            val nextT = (filesSettings.parallelismThreads % maxT) + 1
                            updateCfg(filesSettings.copy(parallelismThreads = nextT))
                        }
                        addToggleRow("Combine .tar.gz by pipe", "Stream tar and gzip in a single pass", filesSettings.pipeTarGz) { updateCfg(filesSettings.copy(pipeTarGz = it)) }
                    }
                    "Elevated Access" -> {
                        addActionRow("Preferred access mode", filesSettings.elevatedMode.label) {
                            val vs = FilesSettingsConfig.ElevatedAccessMode.values()
                            updateCfg(filesSettings.copy(elevatedMode = vs[(filesSettings.elevatedMode.ordinal + 1) % vs.size]))
                        }
                        addToggleRow("Use for Android/[data|obb]", "Prefer UID 2000 elevated access when connected", filesSettings.useElevatedForDataObb) { updateCfg(filesSettings.copy(useElevatedForDataObb = it)) }
                        addToggleRow("Elevated file operations", "Allow copy/move/delete via Shell Daemon / Wireless ADB", filesSettings.elevatedFileOps) { updateCfg(filesSettings.copy(elevatedFileOps = it)) }
                    }
                }
            }

            footer.addView(Button(activity).apply {
                text = "Done"
                isAllCaps = false
                setTextColor(Color.WHITE)
                background = makeRoundedBg("#2563EB", "#60A5FA", 10f)
                setOnClickListener { dialog.dismiss() }
            }, matchWrap())
        }

        renderCategoryContent()
        repaintShell(isDark)
        dialogRepainters[dialog] = { dark ->
            repaintShell(dark)
            renderCategoryContent()
        }
        dialog.show()
    }

    private fun applyViewSortChange() {
        saveViewSortPrefs()
        currentItems = sortItems(currentItems)
        renderFileRows()
    }

    private fun showViewSortSheet() {
        if (!isActivitySafe()) return
        val (dialog, body, footer, repaintShell) = createBottomSheetShell(
            title = "View & Sort",
            subtitle = "Updates list live"
        )

        fun sectionTitle(textStr: String) = TextView(activity).apply {
            text = textStr
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setPadding(0, dp(10), 0, dp(6))
        }

        val viewModeHeader = sectionTitle("View Mode")
        body.addView(viewModeHeader)
        val segRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val modeEntries = listOf(
            ViewMode.DETAILED to "Detailed",
            ViewMode.COMPACT to "Compact",
            ViewMode.GRID to "Grid"
        )
        val modeButtons = mutableListOf<Pair<ViewMode, Button>>()

        val hiddenRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(52)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            isClickable = true
            isFocusable = true
        }
        val hiddenLabel = TextView(activity).apply {
            text = "Show Hidden Files"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val hiddenSwitch = Switch(activity).apply {
            isChecked = showHidden
        }
        hiddenRow.addView(hiddenLabel)
        hiddenRow.addView(hiddenSwitch)

        val sortHeader = sectionTitle("Sort By")
        val sortRow1 = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val sortRow2 = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val sortEntries = listOf(
            SortField.NAME to "Name",
            SortField.SIZE to "Size",
            SortField.DATE to "Date",
            SortField.TYPE to "Type"
        )
        val sortButtons = mutableListOf<Pair<SortField, Button>>()

        val orderRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(52)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            isClickable = true
            isFocusable = true
        }
        val orderLabel = TextView(activity).apply {
            text = "Sort Descending"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val descSwitch = Switch(activity).apply {
            isChecked = !sortAscending
        }
        orderRow.addView(orderLabel)
        orderRow.addView(descSwitch)

        val btnDone = Button(activity).apply {
            isAllCaps = false
            text = "Done"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { runCatching { dialog.dismiss() } }
        }

        val repaintSheet: (Boolean) -> Unit = { d ->
            repaintShell(d)
            val txtPri = Color.parseColor(if (d) "#F2F2F5" else "#0F172A")
            val txtSec = Color.parseColor(if (d) "#9CA3AF" else "#475569")
            val pillFill = if (d) "#16161D" else "#F1F5F9"
            val pillStroke = if (d) "#1E1E26" else "#E2E8F0"
            val activeBg = "#2563EB"
            val activeStroke = "#3B82F6"
            viewModeHeader.setTextColor(txtSec)
            sortHeader.setTextColor(txtSec)
            hiddenRow.background = makeRoundedBg(pillFill, pillStroke, 12f)
            hiddenLabel.setTextColor(txtPri)
            orderRow.background = makeRoundedBg(pillFill, pillStroke, 12f)
            orderLabel.setTextColor(txtPri)
            val trackTint = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(Color.parseColor("#2563EB"), Color.parseColor(if (d) "#334155" else "#CBD5E1"))
            )
            val thumbTint = ColorStateList.valueOf(Color.WHITE)
            hiddenSwitch.trackTintList = trackTint
            hiddenSwitch.thumbTintList = thumbTint
            descSwitch.trackTintList = trackTint
            descSwitch.thumbTintList = thumbTint
            modeButtons.forEach { (mode, b) ->
                val sel = viewMode == mode
                b.background = makeRoundedBg(if (sel) activeBg else pillFill, if (sel) activeStroke else pillStroke, 12f)
                b.setTextColor(if (sel) Color.WHITE else txtPri)
            }
            sortButtons.forEach { (field, b) ->
                val sel = sortField == field
                b.background = makeRoundedBg(if (sel) activeBg else pillFill, if (sel) activeStroke else pillStroke, 12f)
                b.setTextColor(if (sel) Color.WHITE else txtPri)
            }
            btnDone.background = makeRoundedBg(pillFill, pillStroke, 12f)
            btnDone.setTextColor(txtPri)
        }

        modeEntries.forEachIndexed { idx, (mode, label) ->
            val b = Button(activity).apply {
                isAllCaps = false
                text = label
                minWidth = 0
                minHeight = dp(48)
                setPadding(dp(8), dp(6), dp(8), dp(6))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTypeface(null, Typeface.BOLD)
                setOnClickListener {
                    viewMode = mode
                    applyViewSortChange()
                    repaintSheet(isDark)
                }
            }
            modeButtons.add(mode to b)
            segRow.addView(
                b,
                LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                    if (idx < modeEntries.lastIndex) marginEnd = dp(8)
                }
            )
        }
        body.addView(segRow, matchWrap(bottom = dp(10)))
        body.addView(hiddenRow, matchWrap(bottom = dp(6)))

        sortEntries.forEachIndexed { idx, (field, label) ->
            val b = Button(activity).apply {
                isAllCaps = false
                text = label
                minWidth = 0
                minHeight = dp(48)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTypeface(null, Typeface.BOLD)
                setOnClickListener {
                    sortField = field
                    applyViewSortChange()
                    repaintSheet(isDark)
                }
            }
            sortButtons.add(field to b)
            val lp = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                if (idx % 2 == 0) marginEnd = dp(8)
            }
            if (idx < 2) sortRow1.addView(b, lp) else sortRow2.addView(b, lp)
        }
        body.addView(sortHeader)
        body.addView(sortRow1, matchWrap(bottom = dp(8)))
        body.addView(sortRow2, matchWrap(bottom = dp(10)))
        body.addView(orderRow, matchWrap(bottom = dp(4)))

        hiddenSwitch.setOnCheckedChangeListener { _, checked ->
            if (showHidden != checked) {
                showHidden = checked
                applyViewSortChange()
            }
        }
        hiddenRow.setOnClickListener { hiddenSwitch.isChecked = !hiddenSwitch.isChecked }

        descSwitch.setOnCheckedChangeListener { _, checked ->
            val wantAsc = !checked
            if (sortAscending != wantAsc) {
                sortAscending = wantAsc
                applyViewSortChange()
            }
        }
        orderRow.setOnClickListener { descSwitch.isChecked = !descSwitch.isChecked }

        footer.addView(btnDone, matchWrap(top = dp(8)))
        repaintSheet(isDark)
        trackAndShowDialog(dialog, repaintSheet)
    }

    private fun showQuickJumpSheet() {
        val storageLine = runCatching {
            val st = StatFs(LocalAdbEngine.INTERNAL_STORAGE_ROOT)
            val total = st.totalBytes
            val used = (total - st.availableBytes).coerceAtLeast(0L)
            "${formatBytes(used)} / ${formatBytes(total)}"
        }.getOrDefault("")
        val labels = mutableListOf(
            "ROOT  (/)",
            "Internal Storage" + if (storageLine.isNotEmpty()) "  • $storageLine" else "",
            "Download",
            "Music",
            "Documents",
            "Android/data",
            "Android/obb",
            "Android/media",
            "App Storage (Workspace)",
            "+ Add SAF Folder…",
            "Open File…"
        )
        val actions = mutableListOf<() -> Unit>(
            { openAnyPath("/", pushToBackStack = false) },
            { openAnyPath(LocalAdbEngine.INTERNAL_STORAGE_ROOT, pushToBackStack = false) },
            { openAnyPath(LocalAdbEngine.DOWNLOADS_ROOT, pushToBackStack = false) },
            { openAnyPath("${LocalAdbEngine.INTERNAL_STORAGE_ROOT}/Music", pushToBackStack = false) },
            { openAnyPath("${LocalAdbEngine.INTERNAL_STORAGE_ROOT}/Documents", pushToBackStack = false) },
            { openAnyPath(LocalAdbEngine.ANDROID_DATA_ROOT, pushToBackStack = false) },
            { openAnyPath(LocalAdbEngine.ANDROID_OBB_ROOT, pushToBackStack = false) },
            { openAnyPath(LocalAdbEngine.ANDROID_MEDIA_ROOT, pushToBackStack = false) },
            { openAppStorageRoot() },
            { pendingSafExtractArchive = null; pendingSafCopyOutItem = null; onPickTreeUri() },
            { pendingAdbImportDestDir = null; onPickSingleFileUri() }
        )
        loadSafBookmarks().forEach { bm ->
            labels.add("SAF: ${bm.label}")
            actions.add { openSafTreeRoot(Uri.parse(bm.treeUri), bm.label) }
        }
        loadFavorites().forEach { fav ->
            labels.add("★ ${fav.label}  (${formatRootDisplayLabel(fav.path)})")
            actions.add {
                if (fav.isDirectory) openAnyPath(fav.path, pushToBackStack = false)
                else openAnyPath(computeParentPath(fav.path), pushToBackStack = false)
            }
        }
        showThemedListSheet(title = "Go To", items = labels) { which ->
            actions[which]()
        }
    }

    private fun showCreateMenuSheet() {
        val opts = mutableListOf("New Folder", "New File", "New Archive (from selection)…")
        if (isCurrentAdbMode() && !isCurrentRootReadOnly()) {
            opts.add("Copy File In (ADB)…")
        }
        showThemedListSheet(title = "Create", items = opts) { which ->
            when (opts[which]) {
                "New Folder" -> promptNewFolder()
                "New File" -> promptNewFile()
                "New Archive (from selection)…" -> {
                    if (selectedIds.isEmpty()) {
                        multiSelectMode = true
                        updateActionStates()
                        renderFileRows()
                        Toast.makeText(activity, "Tap items to select, then tap Zip", Toast.LENGTH_SHORT).show()
                    } else {
                        openCompressDialog()
                    }
                }
                "Copy File In (ADB)…" -> promptCopyInToCurrentAdbDir()
            }
        }
    }

    private fun promptNewFile() {
        val frame = currentFrame ?: return
        if (frame.mode == SourceMode.APP_STORAGE && frame.localDir == null) {
            Toast.makeText(activity, "Open a writable folder first", Toast.LENGTH_SHORT).show()
            return
        }
        if (isCurrentRootReadOnly()) {
            Toast.makeText(activity, "Cannot create files on a read-only path", Toast.LENGTH_SHORT).show()
            return
        }
        showThemedInputDialog(
            title = "New File",
            hint = "Filename (e.g. notes.txt)",
            positiveLabel = "Create"
        ) { raw ->
            val name = raw.trim()
            if (!PureArchiveEngine.validatePathSegment(name)) {
                Toast.makeText(activity, "Invalid filename", Toast.LENGTH_SHORT).show()
                return@showThemedInputDialog
            }
            ioExecutor.execute {
                val ok = runCatching {
                    when {
                        isCurrentAdbMode() && frame.adbPath != null -> {
                            val engine = transportClientProvider() ?: return@runCatching false
                            val target = LocalAdbEngine.normalizeStoragePath("${frame.adbPath}/$name") ?: return@runCatching false
                            if (LocalAdbEngine.classifyPathTier(target, hasAllFilesAccess()) != LocalAdbEngine.PathTier.ADB_WRITABLE) return@runCatching false
                            val res = engine.exec("touch ${LocalAdbEngine.shellSingleQuote(target)}", timeoutMs = 10_000L)
                            if (res.exitCode == 0) { notifyMediaScanner(listOf(target)); true } else false
                        }
                        frame.mode == SourceMode.SAF_TREE -> {
                            val tUri = frame.treeUri ?: return@runCatching false
                            val docId = frame.documentId ?: return@runCatching false
                            val parentUri = DocumentsContract.buildDocumentUriUsingTree(tUri, docId)
                            DocumentsContract.createDocument(activity.contentResolver, parentUri, guessMimeType(name, "text/plain"), name) != null
                        }
                        frame.localDir != null -> {
                            val f = File(frame.localDir, name)
                            val created = f.createNewFile()
                            if (created) notifyMediaScanner(listOf(f.absolutePath))
                            created
                        }
                        else -> false
                    }
                }.getOrDefault(false)
                mainHandler.post {
                    if (!isDetached.get()) {
                        Toast.makeText(activity, if (ok) "File created" else "Could not create file", Toast.LENGTH_SHORT).show()
                        refreshCurrentDirectory()
                    }
                }
            }
        }
    }

    private fun showOverflowMenu() {
        val opts = listOf(
            if (multiSelectMode) "Exit Multi-select" else "Multi-select",
            "Create ▸",
            "Duplicate & Junk Finder",
            "Storage Analyzer",
            "View & Sort",
            "About",
            "Exit"
        )
        showThemedListSheet(title = "Files", items = opts) { which ->
            when (which) {
                0 -> {
                    if (multiSelectMode) exitMultiSelect()
                    else {
                        multiSelectMode = true
                        updateActionStates()
                        renderFileRows()
                    }
                }
                1 -> showCreateMenuSheet()
                2 -> openDuplicateAndJunkFinder()
                3 -> openStorageAnalyzer()
                4 -> showViewSortSheet()
                5 -> showThemedConfirmDialog(
                    title = "FERRITE Files",
                    message = "Zero-native-library explorer with transparent UID 2000 ADB access for /, /storage, Android/data, Android/obb, and Android/media.\n\nArchive creation: .zip (AES-256 optional), .tar, .tar.gz, .gz.\n.7z requires native C++ libraries not bundled in this build.",
                    positiveLabel = "OK",
                    negativeLabel = null
                )
                6 -> onExitToPrimaryTab()
            }
        }
    }

    private fun openItemInSketch(item: BrowserItem) {
        if (AppLockManager.isDuressSessionActive() ||
            AppLockManager.getInstance(activity).isModuleLocked(AppLockManager.MOD_SKETCH)
        ) {
            FerriteBannerHost.show(activity, "Ferrite Sketch is locked", tone = FerriteBannerHost.Tone.WARNING, isDark = isDark)
            return
        }
        val uri = resolveReadableUri(item)
        if (uri == null) {
            FerriteBannerHost.show(activity, "Could not open image in Sketch", tone = FerriteBannerHost.Tone.ERROR, isDark = isDark)
            return
        }
        val intent = Intent(activity, SketchMiniActivity::class.java).apply {
            putExtra(SketchMiniActivity.EXTRA_SOURCE_URI, uri.toString())
        }
        runCatching { activity.startActivity(intent) }
    }

    private fun sendTextItemToOfflineAi(item: BrowserItem) {
        if (!BuildConfig.IS_FULL_EDITION ||
            AppLockManager.isDuressSessionActive() ||
            AppLockManager.getInstance(activity).isModuleLocked(AppLockManager.MOD_AI_CHAT)
        ) {
            FerriteBannerHost.show(activity, "Offline AI Chat unavailable or locked", tone = FerriteBannerHost.Tone.WARNING, isDark = isDark)
            return
        }
        ioExecutor.execute {
            val snippet = runCatching {
                openItemInputStream(item).use { inp ->
                    val raw = inp.readBytes()
                    String(raw.take(8192).toByteArray(), Charsets.UTF_8)
                }
            }.getOrDefault("")
            mainHandler.post {
                if (isDetached.get() || snippet.isBlank()) return@post
                val prompt = "Analyze file ${item.name}:\n\n${snippet.take(3200)}"
                val intent = Intent(activity, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra(FloatingVolumeService.EXTRA_OPEN_CHAT_PROMPT, prompt)
                }
                runCatching { activity.startActivity(intent) }
            }
        }
    }

    private fun promptExtractSingleZipEntry(item: BrowserItem) {
        val local = item.localFile ?: return
        if (!startBusy("Listing ${item.name}…")) return
        ioExecutor.execute {
            val result = runCatching {
                PureArchiveEngine.openSeekableArchive(local).first.use { src ->
                    PureArchiveEngine.listZipEntriesSeekable(src, 300)
                }
            }.getOrNull()
            finishBusyOnMain {
                val files = result?.entries?.filter { !it.isDirectory && !it.isLink }.orEmpty()
                if (files.isEmpty()) {
                    FerriteBannerHost.show(activity, "No extractable entries found", tone = FerriteBannerHost.Tone.WARNING, isDark = isDark)
                    return@finishBusyOnMain
                }
                val labels = files.take(60).map { "${it.path} (${formatBytes(it.sizeBytes)})" }
                showThemedListSheet(title = "Extract Single Entry", items = labels) { idx ->
                    val chosen = files[idx]
                    ioExecutor.execute {
                        val out = ArchiveInspectorSheet.extractSingleZipEntry(local, chosen.path, getWorkspaceDir())
                        mainHandler.post {
                            if (isDetached.get()) return@post
                            out.onSuccess { dest ->
                                FerriteBannerHost.show(
                                    activity,
                                    "Extracted ${dest.name} to Workspace",
                                    tone = FerriteBannerHost.Tone.SUCCESS,
                                    isDark = isDark
                                )
                            }.onFailure { err ->
                                FerriteBannerHost.show(
                                    activity,
                                    err.message ?: "Single-entry extract failed",
                                    tone = FerriteBannerHost.Tone.ERROR,
                                    isDark = isDark
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private fun openDuplicateAndJunkFinder() {
        val rootDir = currentFrame?.localDir ?: getWorkspaceDir()
        if (!startBusy("Scanning ${rootDir.name} for duplicates & stale junk…")) return
        ioExecutor.execute {
            val collected = mutableListOf<DuplicateFinderEngine.FileEntry>()
            fun walk(dir: File, depth: Int) {
                if (depth > 4 || collected.size >= 1200 || cancelOpFlag.get()) return
                val list = dir.listFiles() ?: return
                for (f in list) {
                    val p = f.absolutePath
                    if (AppLockManager.isExcludedPath(p) || LocalAdbEngine.isProtectedCriticalRoot(p)) continue
                    if (f.isDirectory) {
                        walk(f, depth + 1)
                    } else if (f.isFile) {
                        collected.add(DuplicateFinderEngine.FileEntry(p, f.name, f.length(), f.lastModified()))
                    }
                }
            }
            walk(rootDir, 0)
            val report = DuplicateFinderEngine.scanEntries(
                entries = collected,
                hashProvider = { entry -> DuplicateFinderEngine.computeFileSha256(File(entry.path)) }
            )
            finishBusyOnMain {
                val reclaimCandidates = mutableListOf<File>()
                report.duplicateGroups.forEach { g ->
                    g.files.drop(1).forEach { f -> reclaimCandidates.add(File(f.path)) }
                }
                report.staleApks.forEach { f -> reclaimCandidates.add(File(f.path)) }
                report.oldScreenshots.forEach { f -> reclaimCandidates.add(File(f.path)) }

                if (reclaimCandidates.isEmpty()) {
                    FerriteBannerHost.show(
                        activity,
                        "No duplicates or >30d stale APKs/screenshots found",
                        tone = FerriteBannerHost.Tone.SUCCESS,
                        isDark = isDark
                    )
                    return@finishBusyOnMain
                }

                val totalReclaim = report.duplicateGroups.sumOf { it.reclaimableBytes } +
                    report.staleApks.sumOf { it.sizeBytes } +
                    report.oldScreenshots.sumOf { it.sizeBytes }
                val summary = buildString {
                    appendLine("Duplicate groups: ${report.duplicateGroups.size} (SHA-256 hashes run: ${report.hashOperationsCount})")
                    appendLine("Stale APKs (>30d): ${report.staleApks.size}")
                    appendLine("Old Screenshots (>30d): ${report.oldScreenshots.size}")
                    appendLine("Reclaimable space: ${formatBytes(totalReclaim)}")
                    appendLine()
                    reclaimCandidates.take(15).forEach { f ->
                        appendLine("• ${f.name} (${formatBytes(f.length())})")
                    }
                    if (reclaimCandidates.size > 15) {
                        appendLine("… and ${reclaimCandidates.size - 15} more")
                    }
                }
                showThemedConfirmDialog(
                    title = "Duplicate & Junk Finder",
                    message = summary,
                    positiveLabel = "Clean ${reclaimCandidates.size} File(s)",
                    negativeLabel = "Cancel",
                    isDestructive = true,
                    monospaceMessage = true
                ) {
                    ioExecutor.execute {
                        var deleted = 0
                        reclaimCandidates.forEach { f ->
                            if (!AppLockManager.isExcludedPath(f.absolutePath) && !LocalAdbEngine.isProtectedCriticalRoot(f.absolutePath)) {
                                if (runCatching { f.delete() }.getOrDefault(false)) deleted++
                            }
                        }
                        mainHandler.post {
                            if (!isDetached.get()) {
                                FerriteBannerHost.show(
                                    activity,
                                    "Reclaimed $deleted junk/duplicate file(s)",
                                    tone = FerriteBannerHost.Tone.SUCCESS,
                                    isDark = isDark
                                )
                                refreshCurrentDirectory()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun loadFavorites(): List<FavoriteItem> {
        val raw = prefs.getString(PREF_FAVORITES_JSON, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val obj = arr.optJSONObject(i) ?: return@mapNotNull null
                val p = obj.optString("path").let { LocalAdbEngine.normalizeStoragePath(it) } ?: return@mapNotNull null
                val label = obj.optString("label").ifBlank { p.substringAfterLast('/').ifBlank { p } }
                FavoriteItem(p, label, obj.optBoolean("isDir", true))
            }
        }.getOrDefault(emptyList())
    }

    private fun addFavorite(item: FavoriteItem) {
        val norm = LocalAdbEngine.normalizeStoragePath(item.path) ?: return
        val updated = loadFavorites().filterNot { it.path == norm } + item.copy(path = norm)
        saveFavorites(updated)
    }

    private fun removeFavorite(path: String) {
        val norm = LocalAdbEngine.normalizeStoragePath(path) ?: path
        saveFavorites(loadFavorites().filterNot { it.path == norm })
    }

    private fun saveFavorites(items: List<FavoriteItem>) {
        val arr = JSONArray()
        items.forEach { f ->
            arr.put(JSONObject().put("path", f.path).put("label", f.label).put("isDir", f.isDirectory))
        }
        prefs.edit().putString(PREF_FAVORITES_JSON, arr.toString()).apply()
    }

    private fun formatCompactDate(ms: Long): String {
        if (ms <= 0L) return ""
        val pattern = when {
            filesSettings.showDate && filesSettings.showTime -> "dd/MM/yy h:mm a"
            filesSettings.showDate -> "dd/MM/yy"
            filesSettings.showTime -> "h:mm a"
            else -> return ""
        }
        return SimpleDateFormat(pattern, Locale.US).format(Date(ms)).lowercase(Locale.US)
    }

    // =========================================================================
    // Ferrite v6.6 Wave 1A: Text/Log Editor, Analyzer, Properties & Clipboard
    // =========================================================================

    private fun openInTextEditor(item: BrowserItem, itemTier: LocalAdbEngine.PathTier) {
        val fullPath = item.adbPath ?: item.localFile?.absolutePath ?: item.documentUri?.toString().orEmpty()
        val readOnly = item.isReadOnlyHeader ||
            itemTier == LocalAdbEngine.PathTier.ROOT_READ_ONLY ||
            item.documentUri != null ||
            (item.localFile == null && item.adbPath == null)
        val tierBadge = when (itemTier) {
            LocalAdbEngine.PathTier.DIRECT_WRITABLE -> "DIRECT"
            LocalAdbEngine.PathTier.ADB_WRITABLE -> "ADB UID 2000"
            LocalAdbEngine.PathTier.ROOT_READ_ONLY -> "ROOT READ-ONLY"
            LocalAdbEngine.PathTier.BLOCKED -> "READ-ONLY"
        }
        val editor = TextLogEditorSheet(
            activity = activity,
            isDarkThemeProvider = { isDark },
            registerDialog = { d -> activeDialogs.add(d) },
            unregisterDialog = { d ->
                activeDialogs.remove(d)
                activeTextEditorSheet = null
            }
        )
        editor.setScreenshotProtection(screenshotProtectionEnabled)
        activeTextEditorSheet = editor
        val readBytes: () -> ByteArray = {
            if (item.adbPath != null) {
                val engine = transportClientProvider() ?: throw IOException("Local ADB disconnected")
                val safeSrc = LocalAdbEngine.normalizeStoragePath(item.adbPath) ?: throw IOException("Invalid path")
                val baos = java.io.ByteArrayOutputStream()
                val err = streamAdbFileToOutput(engine, safeSrc, item.sizeBytes, baos, item.name)
                if (err != null) throw IOException(err)
                baos.toByteArray()
            } else {
                openItemInputStream(item).use { it.readBytes() }
            }
        }
        val saveAtomic: ((ByteArray, String) -> String?)? = if (readOnly) null else saveLambda@{ bytes, tempPath ->
            if (item.localFile != null) {
                val target = item.localFile
                val tmpFile = File(tempPath)
                try {
                    FileOutputStream(tmpFile).use { fos ->
                        fos.write(bytes)
                        fos.flush()
                    }
                    if (!tmpFile.renameTo(target)) {
                        // Fallback overwrite if filesystem refuses direct rename over existing file
                        tmpFile.inputStream().use { inp -> target.outputStream().use { out -> inp.copyTo(out) } }
                        runCatching { tmpFile.delete() }
                    }
                    notifyMediaScanner(listOf(target.absolutePath))
                    null
                } catch (t: Throwable) {
                    runCatching { if (tmpFile.exists()) tmpFile.delete() }
                    t.message ?: t.javaClass.simpleName
                }
            } else if (item.adbPath != null) {
                val engine = transportClientProvider() ?: return@saveLambda "Local ADB disconnected"
                val safeDest = LocalAdbEngine.normalizeStoragePath(item.adbPath) ?: return@saveLambda "Invalid target path"
                if (LocalAdbEngine.classifyPathTier(safeDest, hasAllFilesAccess = hasAllFilesAccess()) != LocalAdbEngine.PathTier.ADB_WRITABLE ||
                    LocalAdbEngine.isProtectedCriticalRoot(safeDest)
                ) return@saveLambda "Blocked write to read-only or protected path"
                val copyErr = java.io.ByteArrayInputStream(bytes).use { bais ->
                    copyStreamToAdbFile(engine, bais, tempPath, bytes.size.toLong(), item.name)
                }
                if (copyErr != null) {
                    runCatching { engine.executeShellV2("rm -f ${LocalAdbEngine.shellSingleQuote(tempPath)}", timeoutMs = 8_000L) }
                    return@saveLambda copyErr
                }
                val mvRes = engine.executeShellV2(
                    "mv -f ${LocalAdbEngine.shellSingleQuote(tempPath)} ${LocalAdbEngine.shellSingleQuote(safeDest)}",
                    timeoutMs = 15_000L
                )
                if (mvRes.exitCode != 0) {
                    runCatching { engine.executeShellV2("rm -f ${LocalAdbEngine.shellSingleQuote(tempPath)}", timeoutMs = 8_000L) }
                    mvRes.stderr.ifBlank { mvRes.stdout }.ifBlank { "Atomic rename failed (exit ${mvRes.exitCode})" }
                } else {
                    notifyMediaScanner(listOf(safeDest))
                    null
                }
            } else {
                "Read-only destination"
            }
        }
        editor.open(
            title = item.name,
            fullPath = fullPath,
            isReadOnly = readOnly,
            tierBadge = tierBadge,
            byteSizeHint = item.sizeBytes,
            readBytes = readBytes,
            saveAtomicBytes = saveAtomic,
            onSaved = { refreshCurrentDirectory() }
        )
    }

    private fun openStorageAnalyzer() {
        val frameLocalDir = currentFrame?.localDir
        val targetRoot = when {
            sourceMode == SourceMode.INTERNAL_STORAGE && hasAllFilesAccess() && frameLocalDir != null ->
                frameLocalDir
            hasAllFilesAccess() -> File(LocalAdbEngine.INTERNAL_STORAGE_ROOT)
            else -> getWorkspaceDir()
        }
        val analyzer = StorageSpaceAnalyzer(
            activity = activity,
            isDarkThemeProvider = { isDark },
            registerDialog = { d -> activeDialogs.add(d) },
            unregisterDialog = { d ->
                activeDialogs.remove(d)
                if (activeDialogs.isEmpty()) activeStorageAnalyzer = null
            },
            onOpenCacheCleaner = { onOpenCacheCleaner() }
        )
        analyzer.setScreenshotProtection(screenshotProtectionEnabled)
        activeStorageAnalyzer = analyzer
        analyzer.open(targetRoot) { refreshCurrentDirectory() }
    }

    private fun showPropertiesDialog(item: BrowserItem, itemTier: LocalAdbEngine.PathTier) {
        if (!isActivitySafe()) return
        val pathDisplay = item.adbPath ?: item.localFile?.absolutePath ?: item.documentUri?.toString().orEmpty()
        val tierLabel = when (itemTier) {
            LocalAdbEngine.PathTier.DIRECT_WRITABLE -> "DIRECT_WRITABLE"
            LocalAdbEngine.PathTier.ADB_WRITABLE -> "ADB_WRITABLE (UID 2000)"
            LocalAdbEngine.PathTier.ROOT_READ_ONLY -> "ROOT_READ_ONLY"
            LocalAdbEngine.PathTier.BLOCKED -> "BLOCKED"
        }
        val baseText = buildString {
            append("Name: ").append(item.name).append("\n")
            append("Path: ").append(pathDisplay).append("\n")
            append("Tier: ").append(tierLabel).append("\n")
            append("Type: ").append(if (item.isDirectory) "Directory" else item.mimeType).append("\n")
            if (!item.isDirectory && item.sizeBytes >= 0L) {
                append("Size: ").append(formatBytes(item.sizeBytes)).append(" (${item.sizeBytes} bytes)\n")
            }
            append("Modified: ").append(formatShortDate(item.lastModifiedMs)).append("\n")
        }
        var hashesText = ""
        val msgTv = TextView(activity).apply {
            text = baseText + if (!item.isDirectory && !item.isSymlink) "\nSHA-256: calculating…\nMD5: calculating…" else ""
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setTextIsSelectable(true)
        }
        val dialog = showThemedCustomSheet(
            title = "Properties",
            subtitle = formatRootDisplayLabel(pathDisplay),
            onContent = { body, d ->
                msgTv.background = makeRoundedBg(if (d) "#16161D" else "#F1F5F9", if (d) "#1E1E26" else "#E2E8F0", 12f)
                msgTv.setTextColor(Color.parseColor(if (d) "#F2F2F5" else "#0F172A"))
                if (msgTv.parent == null) body.addView(msgTv, matchWrap())
            },
            primaryLabel = "Close",
            neutralLabel = "Copy Hashes",
            onNeutral = {
                if (hashesText.isNotEmpty()) {
                    val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText(item.name + " checksums", hashesText))
                    Toast.makeText(activity, "Checksums copied", Toast.LENGTH_SHORT).show()
                }
            }
        ) ?: return
        if (!item.isDirectory && !item.isSymlink) {
            ioExecutor.execute {
                val computed = runCatching {
                    if (item.adbPath != null) {
                        val engine = transportClientProvider() ?: throw IOException("Local ADB disconnected")
                        val safeSrc = LocalAdbEngine.normalizeStoragePath(item.adbPath) ?: throw IOException("Invalid path")
                        val stage = File(getAdbStageDir(), "hash_${System.nanoTime()}.bin")
                        try {
                            val err = FileOutputStream(stage).use { out ->
                                streamAdbFileToOutput(engine, safeSrc, item.sizeBytes, out, item.name)
                            }
                            if (err != null) throw IOException(err)
                            val sha = stage.inputStream().use { StorageSpaceAnalyzer.computeDigestHex(it, "SHA-256") }
                            val md5 = stage.inputStream().use { StorageSpaceAnalyzer.computeDigestHex(it, "MD5") }
                            sha to md5
                        } finally {
                            runCatching { if (stage.exists()) stage.delete() }
                        }
                    } else {
                        val sha = openItemInputStream(item).use { StorageSpaceAnalyzer.computeDigestHex(it, "SHA-256") }
                        val md5 = openItemInputStream(item).use { StorageSpaceAnalyzer.computeDigestHex(it, "MD5") }
                        sha to md5
                    }
                }
                mainHandler.post {
                    if (isDetached.get() || !dialog.isShowing) return@post
                    computed.onSuccess { (sha, md5) ->
                        hashesText = "SHA-256: $sha\nMD5: $md5"
                        msgTv.text = baseText + "\n" + hashesText
                    }.onFailure { err ->
                        msgTv.text = baseText + "\nChecksums unavailable: ${err.message ?: err.javaClass.simpleName}"
                    }
                }
            }
        }
    }

    private fun setClipboard(op: ClipboardOp, items: List<BrowserItem>) {
        val valid = items.filterNot { it.isSymlink }
        if (valid.isEmpty()) return
        clipboardEntry = ClipboardEntry(op, valid)
        renderClipboardBar()
        updateActionStates()
        val verb = if (op == ClipboardOp.MOVE) "Cut" else "Copied"
        Toast.makeText(activity, "$verb ${valid.size} item(s). Navigate to destination and tap Paste Here.", Toast.LENGTH_SHORT).show()
    }

    private fun clearClipboard() {
        clipboardEntry = null
        renderClipboardBar()
        updateActionStates()
    }

    private fun renderClipboardBar() {
        if (!uiBuilt) return
        val entry = clipboardEntry
        if (entry == null) {
            clipboardBar.visibility = View.GONE
            return
        }
        clipboardBar.visibility = View.VISIBLE
        val verb = if (entry.op == ClipboardOp.MOVE) "MOVE" else "COPY"
        val summary = if (entry.items.size == 1) entry.items[0].name else "${entry.items.size} items"
        tvClipboardLabel.text = "[$verb] $summary"
    }

    private fun pasteClipboardHere() {
        val entry = clipboardEntry ?: return
        val frame = currentFrame ?: return
        if (frame.mode == SourceMode.APP_STORAGE && frame.localDir == null) {
            Toast.makeText(activity, "Open a writable folder first", Toast.LENGTH_SHORT).show()
            return
        }
        if (isCurrentRootReadOnly()) {
            Toast.makeText(activity, "Destination is read-only", Toast.LENGTH_SHORT).show()
            return
        }
        if (isCurrentAdbMode() && getAdbUnavailableReason() != null) {
            Toast.makeText(activity, "Connect Local ADB first", Toast.LENGTH_SHORT).show()
            return
        }
        val destIsAdb = isCurrentAdbMode() && frame.adbPath != null
        val destIsLocal = (frame.mode == SourceMode.INTERNAL_STORAGE || frame.mode == SourceMode.APP_STORAGE) && frame.localDir != null
        val destIsSaf = frame.mode == SourceMode.SAF_TREE && frame.treeUri != null && frame.documentId != null
        if (!destIsAdb && !destIsLocal && !destIsSaf) return

        val verb = if (entry.op == ClipboardOp.MOVE) "Moving" else "Copying"
        if (!startBusy("$verb ${entry.items.size} item(s)…")) return
        val scanPaths = mutableListOf<String>()
        ioExecutor.execute {
            var okCount = 0
            var failMsg: String? = null
            var bytesDone = 0L
            val totalQueueBytes = entry.items.sumOf { it.sizeBytes.coerceAtLeast(0L) }
            val destBasePath = getCurrentDirectoryPath()
            for ((idx, src) in entry.items.withIndex()) {
                if (waitIfPausedAndCheckCancel()) break
                if (queueSkipFlag.getAndSet(false)) continue
                val elapsedSec = ((System.currentTimeMillis() - opStartedAtMs).coerceAtLeast(1L)) / 1000.0
                val mbPerSec = (bytesDone / (1024.0 * 1024.0)) / elapsedSec
                val remBytes = (totalQueueBytes - bytesDone).coerceAtLeast(0L)
                val etaSec = if (mbPerSec > 0.05) ((remBytes / (1024.0 * 1024.0)) / mbPerSec).toInt() else 0
                postProgress("$verb ${idx + 1}/${entry.items.size} · ${String.format(Locale.US, "%.1f MB/s", mbPerSec)} · ETA ${etaSec}s")
                if (!PureArchiveEngine.validatePathSegment(src.name)) {
                    failMsg = "Skipped unsafe name: ${src.name}"
                    continue
                }
                val srcNorm = (src.adbPath ?: src.localFile?.absolutePath)?.let { LocalAdbEngine.normalizeStoragePath(it) }
                if (src.isDirectory && srcNorm != null && destBasePath != null &&
                    (destBasePath == srcNorm || destBasePath.startsWith("$srcNorm/"))
                ) {
                    failMsg = "Cannot paste folder into itself"
                    continue
                }
                val copyErr = try {
                    val lDir = frame.localDir
                    val aPath = frame.adbPath
                    val tUri = frame.treeUri
                    val docId = frame.documentId
                    when {
                        destIsLocal && lDir != null -> pasteItemToLocalDir(src, lDir, scanPaths)
                        destIsAdb && aPath != null -> pasteItemToAdbDir(src, aPath, scanPaths)
                        destIsSaf && tUri != null && docId != null -> pasteItemToSafDir(src, tUri, docId)
                        else -> "Unsupported destination"
                    }
                } catch (t: Throwable) {
                    t.message ?: t.javaClass.simpleName
                }
                if (copyErr == SAME_LOCATION_SENTINEL) {
                    failMsg = "Skipped ${src.name} (already in destination folder)"
                    continue
                }
                if (copyErr == null) {
                    bytesDone += src.sizeBytes.coerceAtLeast(0L)
                    if (entry.op == ClipboardOp.MOVE) {
                        val delOk = deleteSourceAfterVerifiedMove(src, scanPaths)
                        if (!delOk) {
                            failMsg = "Copied ${src.name}, but failed removing source"
                        } else {
                            okCount++
                        }
                    } else {
                        okCount++
                    }
                } else {
                    failMsg = copyErr
                }
            }
            if (scanPaths.isNotEmpty()) notifyMediaScanner(scanPaths)
            finishBusyOnMain {
                if (failMsg == null) {
                    clipboardEntry = null
                    renderClipboardBar()
                    setStatus("Pasted $okCount/${entry.items.size} item(s)")
                    FerriteBannerHost.show(activity, "Pasted $okCount item(s)", tone = FerriteBannerHost.Tone.SUCCESS, isDark = isDark)
                } else {
                    setStatus(failMsg)
                    FerriteBannerHost.show(activity, failMsg, tone = FerriteBannerHost.Tone.WARNING, isDark = isDark)
                }
                refreshCurrentDirectory()
            }
        }
    }

    private fun pasteItemToLocalDir(src: BrowserItem, destParent: File, scanPaths: MutableList<String>): String? {
        val target = File(destParent, src.name)
        if (src.localFile != null) {
            if (src.localFile.canonicalPath == target.canonicalPath) return SAME_LOCATION_SENTINEL
            if (src.isDirectory) {
                if (!src.localFile.copyRecursively(target, overwrite = true)) return "Directory copy failed"
            } else {
                src.localFile.inputStream().use { inp -> target.outputStream().use { out -> inp.copyTo(out) } }
            }
            scanPaths.add(target.absolutePath)
            return null
        }
        if (src.adbPath != null) {
            val engine = transportClientProvider() ?: return "Local ADB disconnected"
            val safeSrc = LocalAdbEngine.normalizeStoragePath(src.adbPath) ?: return "Invalid source path"
            if (src.isDirectory) {
                target.mkdirs()
                val (children, _, _) = loadAdbChildren(safeSrc, tieredRootMode = true)
                for (child in children.filterNot { it.isSymlink }) {
                    val err = pasteItemToLocalDir(child, target, scanPaths)
                    if (err != null) return err
                }
                return null
            }
            val err = FileOutputStream(target).use { out -> streamAdbFileToOutput(engine, safeSrc, src.sizeBytes, out, src.name) }
            if (err != null) {
                runCatching { if (target.exists()) target.delete() }
                return err
            }
            scanPaths.add(target.absolutePath)
            return null
        }
        if (src.documentUri != null && !src.isDirectory) {
            openItemInputStream(src).use { inp -> target.outputStream().use { out -> inp.copyTo(out) } }
            scanPaths.add(target.absolutePath)
            return null
        }
        return "Unsupported paste source"
    }

    private fun pasteItemToAdbDir(src: BrowserItem, destParentRaw: String, scanPaths: MutableList<String>): String? {
        val engine = transportClientProvider() ?: return "Local ADB disconnected"
        val destParent = LocalAdbEngine.normalizeStoragePath(destParentRaw) ?: return "Invalid destination"
        if (LocalAdbEngine.classifyPathTier(destParent, hasAllFilesAccess = hasAllFilesAccess()) != LocalAdbEngine.PathTier.ADB_WRITABLE) {
            return "Destination is read-only"
        }
        val destPath = LocalAdbEngine.normalizeStoragePath("$destParent/${src.name}") ?: return "Invalid path"
        if (LocalAdbEngine.isProtectedCriticalRoot(destPath)) return "Blocked protected root"
        if (src.adbPath != null) {
            val safeSrc = LocalAdbEngine.normalizeStoragePath(src.adbPath) ?: return "Invalid source"
            if (safeSrc == destPath) return SAME_LOCATION_SENTINEL
            val res = engine.executeShellV2(
                "cp -r ${LocalAdbEngine.shellSingleQuote(safeSrc)} ${LocalAdbEngine.shellSingleQuote(destPath)}",
                timeoutMs = 120_000L
            )
            if (res.exitCode != 0) return res.stderr.ifBlank { res.stdout }.ifBlank { "ADB cp failed" }
            scanPaths.add(destPath)
            return null
        }
        if (src.localFile != null && src.isDirectory) {
            val mk = engine.executeShellV2("mkdir -p ${LocalAdbEngine.shellSingleQuote(destPath)}", timeoutMs = 15_000L)
            if (mk.exitCode != 0) return "mkdir failed"
            src.localFile.listFiles()?.forEach { child ->
                val childItem = BrowserItem(
                    id = child.absolutePath,
                    name = child.name,
                    isDirectory = child.isDirectory,
                    sizeBytes = if (child.isFile) child.length() else 0L,
                    lastModifiedMs = child.lastModified(),
                    mimeType = "",
                    localFile = child
                )
                val err = pasteItemToAdbDir(childItem, destPath, scanPaths)
                if (err != null) return err
            }
            return null
        }
        if (!src.isDirectory) {
            val err = openItemInputStream(src).use { inp -> copyStreamToAdbFile(engine, inp, destPath, src.sizeBytes, src.name) }
            if (err == null) scanPaths.add(destPath)
            return err
        }
        return "Folder copy from SAF to ADB is not supported"
    }

    private fun pasteItemToSafDir(src: BrowserItem, treeUri: Uri, parentDocId: String): String? {
        if (src.isDirectory) return "Use Extract/Compress for folders into SAF"
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
        val mime = guessMimeType(src.name, "application/octet-stream")
        val created = DocumentsContract.createDocument(activity.contentResolver, parentUri, mime, src.name)
            ?: return "SAF provider failed to create ${src.name}"
        val out = activity.contentResolver.openOutputStream(created) ?: return "Could not open SAF output"
        return try {
            if (src.adbPath != null) {
                val engine = transportClientProvider() ?: return "Local ADB disconnected"
                val safeSrc = LocalAdbEngine.normalizeStoragePath(src.adbPath) ?: return "Invalid source"
                out.use { streamAdbFileToOutput(engine, safeSrc, src.sizeBytes, it, src.name) }
            } else {
                openItemInputStream(src).use { inp -> out.use { o -> inp.copyTo(o) } }
                null
            }
        } catch (t: Throwable) {
            runCatching { DocumentsContract.deleteDocument(activity.contentResolver, created) }
            t.message ?: t.javaClass.simpleName
        }
    }

    private fun deleteSourceAfterVerifiedMove(src: BrowserItem, scanPaths: MutableList<String>): Boolean {
        val rawPath = src.adbPath ?: src.localFile?.absolutePath
        if (rawPath != null && (LocalAdbEngine.isProtectedCriticalRoot(rawPath) || !LocalAdbEngine.canDeleteOrRenameTieredPath(rawPath))) {
            return false
        }
        return runCatching {
            when {
                src.localFile != null -> {
                    val ok = src.localFile.deleteRecursively()
                    if (ok) scanPaths.add(src.localFile.absolutePath)
                    ok
                }
                src.documentUri != null -> DocumentsContract.deleteDocument(activity.contentResolver, src.documentUri)
                src.adbPath != null -> {
                    val engine = transportClientProvider() ?: return@runCatching false
                    val res = engine.executeShellV2("rm -rf ${LocalAdbEngine.shellSingleQuote(src.adbPath)}", timeoutMs = 30_000L)
                    if (res.exitCode == 0) {
                        scanPaths.add(src.adbPath)
                        true
                    } else false
                }
                else -> false
            }
        }.getOrDefault(false)
    }

    private fun notifyMediaScanner(paths: List<String>) {
        val shared = paths.mapNotNull { LocalAdbEngine.normalizeStoragePath(it) }
            .filter { it.startsWith("${LocalAdbEngine.INTERNAL_STORAGE_ROOT}/") }
            .distinct()
        if (shared.isEmpty()) return
        runCatching {
            MediaScannerConnection.scanFile(activity, shared.toTypedArray(), null, null)
        }
    }

    private fun buildConfinedChildPath(root: String, segments: List<String>): String {
        if (segments.isEmpty()) return LocalAdbEngine.confineAndroidDataOrObbPath(root)
            ?: throw PureArchiveEngine.ArchiveSecurityException("Unsafe ADB root: $root")
        segments.forEach { seg ->
            if (!PureArchiveEngine.validatePathSegment(seg)) {
                throw PureArchiveEngine.ArchiveSecurityException("Invalid path segment: $seg")
            }
        }
        val joined = root.trimEnd('/') + "/" + segments.joinToString("/")
        return LocalAdbEngine.confineAndroidDataOrObbPath(joined)
            ?: throw PureArchiveEngine.ArchiveSecurityException("Escaped Android/data or Android/obb confinement: $joined")
    }

    private fun isAdbConnected(): Boolean = transportClientProvider()?.isConnected() == true

    private fun getAdbStageDir(): File =
        File(activity.cacheDir, "zarchive_adb_stage").apply { if (!exists()) mkdirs() }

    private fun cleanupAdbStageDir() {
        runCatching {
            val dir = File(activity.cacheDir, "zarchive_adb_stage")
            if (dir.exists()) {
                dir.listFiles()?.forEach { f -> runCatching { f.deleteRecursively() } }
            }
        }
    }

    private fun getParallelStageDir(): File =
        File(activity.cacheDir, "zarchive_parallel_stage").apply { if (!exists()) mkdirs() }

    private fun cleanupParallelStageDir() {
        runCatching {
            val dir = File(activity.cacheDir, "zarchive_parallel_stage")
            if (dir.exists()) {
                dir.listFiles()?.forEach { f -> runCatching { f.deleteRecursively() } }
            }
        }
    }

    private fun loadSafBookmarks(): List<SafBookmark> {
        val raw = prefs.getString(PREF_SAF_BOOKMARKS_JSON, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val obj = arr.optJSONObject(i) ?: return@mapNotNull null
                val uri = obj.optString("uri").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val label = obj.optString("label").ifBlank { "SAF Folder" }
                SafBookmark(uri, label)
            }
        }.getOrDefault(emptyList())
    }

    private fun saveSafBookmark(bookmark: SafBookmark) {
        val updated = loadSafBookmarks().filterNot { it.treeUri == bookmark.treeUri } + bookmark
        val arr = JSONArray()
        updated.forEach { b ->
            arr.put(JSONObject().put("uri", b.treeUri).put("label", b.label))
        }
        prefs.edit().putString(PREF_SAF_BOOKMARKS_JSON, arr.toString()).apply()
    }

    private fun removeSafBookmark(treeUriStr: String) {
        val updated = loadSafBookmarks().filterNot { it.treeUri == treeUriStr }
        val arr = JSONArray()
        updated.forEach { b ->
            arr.put(JSONObject().put("uri", b.treeUri).put("label", b.label))
        }
        prefs.edit().putString(PREF_SAF_BOOKMARKS_JSON, arr.toString()).apply()
    }

    private fun resolveTreeLabel(treeUri: Uri): String {
        val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
        return docId?.substringAfter(':')?.substringAfterLast('/')?.ifBlank { docId } ?: "SAF Folder"
    }

    private fun querySingleDocumentMeta(uri: Uri): Triple<String, Long, Long> {
        var name = "document"
        var size = -1L
        var modified = 0L
        runCatching {
            activity.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED),
                null, null, null
            )?.use { c ->
                if (c.moveToFirst()) {
                    val n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val s = c.getColumnIndex(OpenableColumns.SIZE)
                    val m = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                    if (n >= 0) c.getString(n)?.takeIf { it.isNotBlank() }?.let { name = it }
                    if (s >= 0 && !c.isNull(s)) size = c.getLong(s)
                    if (m >= 0 && !c.isNull(m)) modified = c.getLong(m)
                }
            }
        }
        return Triple(name, size, modified)
    }

    private fun buildBreadcrumbText(): String {
        val parts = backStack.map { formatRootDisplayLabel(it.label) } + listOfNotNull(currentFrame?.label?.let { formatRootDisplayLabel(it) })
        return parts.joinToString(" / ")
    }

    private fun getWorkspaceDir(): File {
        return File(activity.filesDir, "zarchive_workspace").apply { if (!exists()) mkdirs() }
    }

    private fun queryAvailableBytes(): Long {
        return runCatching { StatFs(activity.filesDir.path).availableBytes }.getOrDefault(0L)
    }

    private fun guessMimeType(fileName: String, providerMime: String?): String {
        if (!providerMime.isNullOrBlank() && providerMime != "application/octet-stream") return providerMime
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when (ext) {
            "apk" -> "application/vnd.android.package-archive"
            "zip", "apks", "xapk", "apkm" -> "application/zip"
            "gz", "tgz" -> "application/gzip"
            "tar" -> "application/x-tar"
            "7z" -> "application/x-7z-compressed"
            "rar" -> "application/vnd.rar"
            "bz2" -> "application/x-bzip2"
            "xz" -> "application/x-xz"
            "obb" -> "application/octet-stream"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
        }
    }

    private fun formatShortDate(ms: Long): String {
        if (ms <= 0L) return "—"
        return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(ms))
    }

    private fun formatBytes(bytes: Long): String {
        val b = bytes.coerceAtLeast(0L)
        return when {
            b >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f GB", b / (1024.0 * 1024.0 * 1024.0))
            b >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", b / (1024.0 * 1024.0))
            b >= 1024L -> String.format(Locale.US, "%.1f KB", b / 1024.0)
            else -> "$b B"
        }
    }

    private fun setStatus(msg: String) {
        lastLoadedStatus = msg
        if (uiBuilt) tvStatusBanner.text = msg
    }

    private fun trackAndShowDialog(dialog: Dialog, repainter: ((Boolean) -> Unit)? = null) {
        if (!isActivitySafe()) return
        applyDialogWindowSecurity(dialog)
        activeDialogs.add(dialog)
        if (repainter != null) dialogRepainters[dialog] = repainter
        dialog.setOnDismissListener {
            activeDialogs.remove(dialog)
            dialogRepainters.remove(dialog)
        }
        runCatching { dialog.show() }
    }

    private data class SheetShell(
        val dialog: Dialog,
        val body: LinearLayout,
        val footer: LinearLayout,
        val repaint: (Boolean) -> Unit
    )

    private fun makeSheetTopRoundedBg(fillHex: String, strokeHex: String, radiusDp: Float): GradientDrawable {
        val r = radiusDp * activity.resources.displayMetrics.density
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            setColor(Color.parseColor(fillHex))
            setStroke(dp(1), Color.parseColor(strokeHex))
        }
    }

    private fun createBottomSheetShell(
        title: String,
        subtitle: String? = null,
        maxHeightFraction: Float = 0.78f
    ): SheetShell {
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            FerritePlatformCompat.setSoftInputAdjustResizeCompat(this)
        }
        applyDialogWindowSecurity(dialog)

        val shell = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(16))
        }
        val handle = View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(12)
            }
        }
        val titleTv = TextView(activity).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTypeface(null, Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        shell.addView(handle)
        shell.addView(titleTv)
        val subTv: TextView? = if (!subtitle.isNullOrBlank()) {
            TextView(activity).apply {
                text = subtitle
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, dp(2), 0, dp(6))
            }.also { shell.addView(it) }
        } else {
            null
        }
        val scroll = ScrollView(activity).apply {
            isFillViewport = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(6)
                weight = 1f
            }
        }
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(body, matchWrap())
        shell.addView(scroll)

        val footer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        shell.addView(footer, matchWrap())

        ViewCompat.setOnApplyWindowInsetsListener(shell) { v, insets ->
            val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            val navBottom = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
            val extraBottom = imeBottom.coerceAtLeast(navBottom)
            v.setPadding(dp(16), dp(10), dp(16), dp(16) + extraBottom)
            insets
        }

        val repaint: (Boolean) -> Unit = { d ->
            shell.background = makeSheetTopRoundedBg(if (d) "#0E0E12" else "#FFFFFF", if (d) "#1E1E26" else "#E2E8F0", 20f)
            handle.background = makeRoundedBg(if (d) "#2E2E3A" else "#CBD5E1", if (d) "#2E2E3A" else "#CBD5E1", 2f)
            titleTv.setTextColor(Color.parseColor(if (d) "#F2F2F5" else "#0F172A"))
            subTv?.setTextColor(Color.parseColor(if (d) "#9CA3AF" else "#475569"))
        }
        repaint(isDark)

        dialog.setContentView(shell)
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        // Cap max height cleanly without collapsing behind the soft keyboard on API 35+
        val maxPx = (activity.resources.displayMetrics.heightPixels * maxHeightFraction).toInt()
        shell.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            if (bottom - top > maxPx) {
                dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, maxPx)
            }
        }
        return SheetShell(dialog, body, footer, repaint)
    }

    private fun showThemedListSheet(
        title: String,
        items: List<String>,
        subtitle: String? = null,
        destructiveLabels: Set<String> = emptySet(),
        onSelect: (Int) -> Unit
    ) {
        if (!isActivitySafe()) return
        val (dialog, body, footer, repaintShell) = createBottomSheetShell(title = title, subtitle = subtitle)
        val rowViews = mutableListOf<Triple<TextView, View, Boolean>>()
        items.forEachIndexed { idx, label ->
            val isDestructive = label in destructiveLabels
            val rowTv = TextView(activity).apply {
                text = label
                minHeight = dp(48)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(12), dp(12), dp(12))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTypeface(null, if (isDestructive) Typeface.BOLD else Typeface.NORMAL)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    runCatching { dialog.dismiss() }
                    onSelect(idx)
                }
            }
            val divider = View(activity).apply {
                visibility = if (idx < items.lastIndex) View.VISIBLE else View.GONE
            }
            body.addView(rowTv, matchWrap())
            body.addView(divider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))
            rowViews.add(Triple(rowTv, divider, isDestructive))
        }
        val btnClose = Button(activity).apply {
            isAllCaps = false
            text = "Close"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { runCatching { dialog.dismiss() } }
        }
        footer.addView(btnClose, matchWrap(top = dp(10)))

        val repaint: (Boolean) -> Unit = { d ->
            repaintShell(d)
            val txtPri = Color.parseColor(if (d) "#F2F2F5" else "#0F172A")
            val divCol = Color.parseColor(if (d) "#1E1E26" else "#E2E8F0")
            val pillBg = if (d) "#16161D" else "#F1F5F9"
            val pillStroke = if (d) "#1E1E26" else "#E2E8F0"
            rowViews.forEach { (tv, div, isDest) ->
                tv.setTextColor(if (isDest) Color.parseColor("#EF4444") else txtPri)
                div.setBackgroundColor(divCol)
            }
            btnClose.background = makeRoundedBg(pillBg, pillStroke, 12f)
            btnClose.setTextColor(txtPri)
        }
        repaint(isDark)
        trackAndShowDialog(dialog, repaint)
    }

    private fun showThemedConfirmDialog(
        title: String,
        message: String,
        positiveLabel: String = "OK",
        negativeLabel: String? = "Cancel",
        neutralLabel: String? = null,
        isDestructive: Boolean = false,
        monospaceMessage: Boolean = false,
        onPositive: () -> Unit = {},
        onNeutral: (() -> Unit)? = null,
        onNegative: (() -> Unit)? = null
    ) {
        if (!isActivitySafe()) return
        val dlg = Dialog(activity)
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(16))
        }
        val titleTv = TextView(activity).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
            setTypeface(null, Typeface.BOLD)
        }
        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
                bottomMargin = dp(14)
            }
        }
        val msgTv = TextView(activity).apply {
            text = message
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (monospaceMessage) 11.5f else 13.5f)
            if (monospaceMessage) {
                typeface = Typeface.MONOSPACE
                fontFeatureSettings = "tnum"
            }
            setTextIsSelectable(monospaceMessage)
        }
        scroll.addView(msgTv, matchWrap())

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnNeg: Button? = if (negativeLabel != null) {
            Button(activity).apply {
                isAllCaps = false
                text = negativeLabel
                minWidth = 0
                minHeight = dp(48)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTypeface(null, Typeface.BOLD)
                setOnClickListener {
                    runCatching { dlg.dismiss() }
                    onNegative?.invoke()
                }
            }
        } else null
        val btnNeu: Button? = if (neutralLabel != null) {
            Button(activity).apply {
                isAllCaps = false
                text = neutralLabel
                minWidth = 0
                minHeight = dp(48)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTypeface(null, Typeface.BOLD)
                setOnClickListener {
                    runCatching { dlg.dismiss() }
                    onNeutral?.invoke()
                }
            }
        } else null
        val btnPos = Button(activity).apply {
            isAllCaps = false
            text = positiveLabel
            minWidth = 0
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener {
                runCatching { dlg.dismiss() }
                onPositive()
            }
        }
        if (btnNeg != null) {
            btnRow.addView(btnNeg, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(8) })
        }
        if (btnNeu != null) {
            btnRow.addView(btnNeu, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(8) })
        }
        btnRow.addView(btnPos, LinearLayout.LayoutParams(0, dp(48), 1f))

        card.addView(titleTv)
        card.addView(scroll)
        card.addView(btnRow, matchWrap())

        val repaint: (Boolean) -> Unit = { d ->
            card.background = makeRoundedBg(if (d) "#0E0E12" else "#FFFFFF", if (d) "#1E1E26" else "#E2E8F0", 16f)
            titleTv.setTextColor(Color.parseColor(if (d) "#F2F2F5" else "#0F172A"))
            msgTv.setTextColor(Color.parseColor(if (d) "#9CA3AF" else "#475569"))
            val secBg = if (d) "#16161D" else "#F1F5F9"
            val secStroke = if (d) "#1E1E26" else "#E2E8F0"
            val secText = Color.parseColor(if (d) "#F2F2F5" else "#0F172A")
            btnNeg?.background = makeRoundedBg(secBg, secStroke, 12f)
            btnNeg?.setTextColor(secText)
            btnNeu?.background = makeRoundedBg(secBg, secStroke, 12f)
            btnNeu?.setTextColor(Color.parseColor("#2563EB"))
            btnPos.background = makeRoundedBg(
                if (isDestructive) "#EF4444" else "#2563EB",
                if (isDestructive) "#F87171" else "#3B82F6",
                12f
            )
            btnPos.setTextColor(Color.WHITE)
        }
        repaint(isDark)

        dlg.setContentView(card)
        val dm = activity.resources.displayMetrics
        dlg.window?.setLayout((dm.widthPixels * 0.92f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        if (monospaceMessage) {
            val maxH = (dm.heightPixels * 0.72f).toInt()
            card.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
                if (bottom - top > maxH) {
                    dlg.window?.setLayout((dm.widthPixels * 0.92f).toInt(), maxH)
                }
            }
        }
        trackAndShowDialog(dlg, repaint)
    }

    private fun showThemedInputDialog(
        title: String,
        message: String? = null,
        initialText: String = "",
        hint: String = "",
        isPassword: Boolean = false,
        monospace: Boolean = false,
        positiveLabel: String = "Save",
        neutralLabel: String? = null,
        negativeLabel: String = "Cancel",
        onNeutral: ((String) -> Unit)? = null,
        onNegative: (() -> Unit)? = null,
        onPositive: (String) -> Unit
    ) {
        if (!isActivitySafe()) return
        val (dialog, body, footer, repaintShell) = createBottomSheetShell(
            title = title,
            subtitle = message,
            maxHeightFraction = 0.85f
        )
        val input = EditText(activity).apply {
            setText(initialText)
            this.hint = hint
            isSingleLine = true
            minHeight = dp(48)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (monospace) 12.5f else 14f)
            if (monospace) typeface = Typeface.MONOSPACE
            if (isPassword) {
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            setSelection(text?.length ?: 0)
        }
        body.addView(input, matchWrap(top = dp(4), bottom = dp(10)))

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnNeg = Button(activity).apply {
            isAllCaps = false
            text = negativeLabel
            minWidth = 0
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener {
                runCatching { dialog.dismiss() }
                onNegative?.invoke()
            }
        }
        val btnNeu: Button? = if (neutralLabel != null) {
            Button(activity).apply {
                isAllCaps = false
                text = neutralLabel
                minWidth = 0
                minHeight = dp(48)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTypeface(null, Typeface.BOLD)
                setOnClickListener {
                    val value = input.text?.toString().orEmpty()
                    runCatching { dialog.dismiss() }
                    onNeutral?.invoke(value)
                }
            }
        } else null
        val btnPos = Button(activity).apply {
            isAllCaps = false
            text = positiveLabel
            minWidth = 0
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener {
                val value = input.text?.toString().orEmpty()
                runCatching { dialog.dismiss() }
                onPositive(value)
            }
        }
        btnRow.addView(btnNeg, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(8) })
        if (btnNeu != null) {
            btnRow.addView(btnNeu, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(8) })
        }
        btnRow.addView(btnPos, LinearLayout.LayoutParams(0, dp(48), 1f))
        footer.addView(btnRow, matchWrap(top = dp(4)))

        val repaint: (Boolean) -> Unit = { d ->
            repaintShell(d)
            val txtPri = Color.parseColor(if (d) "#F2F2F5" else "#0F172A")
            val txtSec = Color.parseColor(if (d) "#9CA3AF" else "#475569")
            val fill = if (d) "#16161D" else "#F1F5F9"
            val stroke = if (d) "#1E1E26" else "#E2E8F0"
            input.background = makeRoundedBg(fill, stroke, 12f)
            input.setTextColor(txtPri)
            input.setHintTextColor(txtSec)
            btnNeg.background = makeRoundedBg(fill, stroke, 12f)
            btnNeg.setTextColor(txtPri)
            btnNeu?.background = makeRoundedBg(fill, stroke, 12f)
            btnNeu?.setTextColor(Color.parseColor("#2563EB"))
            btnPos.background = makeRoundedBg("#2563EB", "#3B82F6", 12f)
            btnPos.setTextColor(Color.WHITE)
        }
        repaint(isDark)
        trackAndShowDialog(dialog, repaint)
        input.post {
            input.requestFocus()
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun showThemedCustomSheet(
        title: String,
        subtitle: String? = null,
        onContent: (LinearLayout, Boolean) -> Unit,
        primaryLabel: String = "Close",
        neutralLabel: String? = null,
        onNeutral: (() -> Unit)? = null
    ): Dialog? {
        if (!isActivitySafe()) return null
        val (dialog, body, footer, repaintShell) = createBottomSheetShell(title = title, subtitle = subtitle)
        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnNeu: Button? = if (neutralLabel != null) {
            Button(activity).apply {
                isAllCaps = false
                text = neutralLabel
                minWidth = 0
                minHeight = dp(48)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTypeface(null, Typeface.BOLD)
                setOnClickListener { onNeutral?.invoke() }
            }
        } else null
        val btnPri = Button(activity).apply {
            isAllCaps = false
            text = primaryLabel
            minWidth = 0
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { runCatching { dialog.dismiss() } }
        }
        if (btnNeu != null) {
            btnRow.addView(btnNeu, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(8) })
        }
        btnRow.addView(btnPri, LinearLayout.LayoutParams(0, dp(48), 1f))
        footer.addView(btnRow, matchWrap(top = dp(10)))

        val repaint: (Boolean) -> Unit = { d ->
            repaintShell(d)
            onContent(body, d)
            val fill = if (d) "#16161D" else "#F1F5F9"
            val stroke = if (d) "#1E1E26" else "#E2E8F0"
            btnNeu?.background = makeRoundedBg(fill, stroke, 12f)
            btnNeu?.setTextColor(Color.parseColor("#2563EB"))
            btnPri.background = makeRoundedBg("#2563EB", "#3B82F6", 12f)
            btnPri.setTextColor(Color.WHITE)
        }
        repaint(isDark)
        trackAndShowDialog(dialog, repaint)
        return dialog
    }

    private fun createCard(topMargin: Int = 0): LinearLayout {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        card.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { this.topMargin = topMargin }
        themedCards.add(card)
        return card
    }

    private fun createPillButton(label: String, onClick: () -> Unit): Button {
        return Button(activity).apply {
            isAllCaps = false
            text = label
            minWidth = 0
            minHeight = dp(48)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { onClick() }
        }
    }

    private fun createSecondaryButton(label: String, onClick: () -> Unit): Button {
        return createPillButton(label, onClick).also { themedSecondaryButtons.add(it) }
    }

    private fun stylePillButton(btn: Button, selected: Boolean, accentHex: String = "#2563EB") {
        btn.background = if (selected) {
            makeRoundedBg(accentHex, "#3B82F6", 10f)
        } else {
            makeRoundedBg(if (isDark) "#16161D" else "#F1F5F9", if (isDark) "#262D40" else "#CBD5E1", 10f)
        }
        btn.setTextColor(
            if (selected) Color.WHITE else Color.parseColor(if (isDark) "#E2E8F0" else "#0F172A")
        )
    }

    private fun wrapWithEnd(marginEndPx: Int): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = marginEndPx
        }
    }

    private fun matchWrap(top: Int = 0, bottom: Int = 0): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = top
            bottomMargin = bottom
        }
    }

    private fun makeRoundedBg(fillHex: String, strokeHex: String, radiusDp: Float): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * activity.resources.displayMetrics.density
            setColor(Color.parseColor(fillHex))
            setStroke(dp(1), Color.parseColor(strokeHex))
        }
    }

    private fun dp(value: Int): Int {
        return (value * activity.resources.displayMetrics.density).toInt().coerceAtLeast(1)
    }

    companion object {
        private const val SAME_LOCATION_SENTINEL = "__FERRITE_SAME_DIR__"
        const val STAGING_MAX_AGE_MS = 15L * 60L * 1000L
        private val activeTempPaths = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

        fun registerActiveTempPath(path: String?) {
            if (!path.isNullOrBlank()) activeTempPaths.add(path)
        }

        fun unregisterActiveTempPath(path: String?) {
            if (!path.isNullOrBlank()) activeTempPaths.remove(path)
        }

        /**
         * Context-backed convenience wrapper invoking [pruneStagingDirs] on app cacheDir.
         * Cold start uses forceAll=true; onTrimMemory uses forceAll=false (15m staleness guard).
         */
        fun pruneStagingDirs(context: Context, forceAll: Boolean): Int =
            runCatching {
                pruneStagingDirs(
                    cacheDir = context.cacheDir,
                    forceAll = forceAll,
                    activePaths = activeTempPaths.toSet()
                )
            }.getOrDefault(0)

        /**
         * Pure-JVM testable staging & orphan temp cleaner for zarchive_adb_stage/,
         * zarchive_parallel_stage/, and stray .ferrite_tmp files inside [cacheDir].
         * - When [forceAll] is true (cold start): removes all staged & non-active .ferrite_tmp files.
         * - When [forceAll] is false (onTrimMemory): only removes files older than [maxAgeMs] (15m)
         *   and never deletes paths present in [activePaths].
         */
        fun pruneStagingDirs(
            cacheDir: File,
            forceAll: Boolean,
            nowMs: Long = System.currentTimeMillis(),
            maxAgeMs: Long = STAGING_MAX_AGE_MS,
            activePaths: Set<String> = activeTempPaths.toSet()
        ): Int {
            var deleted = 0
            fun shouldDelete(file: File): Boolean {
                val abs = runCatching { file.canonicalPath }.getOrElse { file.absolutePath }
                val raw = file.absolutePath
                if (activePaths.contains(abs) || activePaths.contains(raw)) return false
                if (forceAll) return true
                return (nowMs - file.lastModified()) > maxAgeMs
            }

            fun sweepDir(dir: File, onlyFerriteTmp: Boolean) {
                if (!dir.exists() || !dir.isDirectory) return
                val children = dir.listFiles() ?: return
                for (child in children) {
                    if (child.isDirectory) {
                        sweepDir(child, onlyFerriteTmp)
                        if (!onlyFerriteTmp && forceAll && (child.listFiles()?.isEmpty() == true)) {
                            if (runCatching { child.delete() }.getOrDefault(false)) deleted++
                        }
                    } else {
                        if (onlyFerriteTmp && !child.name.endsWith(".ferrite_tmp")) continue
                        if (shouldDelete(child)) {
                            if (runCatching { child.delete() }.getOrDefault(false)) deleted++
                        }
                    }
                }
            }

            sweepDir(File(cacheDir, "zarchive_adb_stage"), onlyFerriteTmp = false)
            sweepDir(File(cacheDir, "zarchive_parallel_stage"), onlyFerriteTmp = false)
            sweepDir(cacheDir, onlyFerriteTmp = true)
            return deleted
        }
        const val PREF_SAF_BOOKMARKS_JSON = "zarchive_saf_bookmarks_json"
        const val PREF_VIEW_MODE = "zarchive_view_mode"
        const val PREF_SHOW_HIDDEN = "zarchive_show_hidden"
        const val PREF_SORT_FIELD = "zarchive_sort_field"
        const val PREF_SORT_ASC = "zarchive_sort_asc"
        const val PREF_FAVORITES_JSON = "zarchive_favorites_json"
        private const val PROGRESS_THROTTLE_MS = 120L

        /**
         * Pure-JVM root label normalizer: standardizes /storage/emulated/0 -> "Internal Storage"
         * while preserving subfolders and "/".
         */
        fun formatRootDisplayLabel(path: String): String {
            val trimmed = path.trim().replace('\\', '/')
            if (trimmed.isEmpty() || trimmed == "/") return "/"
            val clean = trimmed.trimEnd('/')
            if (clean == "/storage/emulated/0" || clean == "0") return "Internal Storage"
            if (clean.startsWith("content://")) return clean.substringAfterLast(':').substringAfterLast('/').ifBlank { "SAF Folder" }
            return clean.substringAfterLast('/').ifBlank { clean }
        }

        fun formatParentBreadcrumb(path: String): String {
            val clean = path.trim().replace('\\', '/').trimEnd('/')
            if (clean.isEmpty() || clean == "/") return "ROOT"
            if (clean == "/storage/emulated/0") return "Storage"
            val parent = clean.substringBeforeLast('/', "")
            return when {
                parent.isEmpty() || parent == "/" -> "/"
                parent == "/storage/emulated/0" -> "Internal Storage"
                else -> parent.replace("/storage/emulated/0", "Internal Storage")
            }
        }

        fun isRestricted0711Parent(path: String): Boolean {
            val clean = path.trim().replace('\\', '/').trimEnd('/')
            return clean == "/storage/emulated" || clean == "/data"
        }

        fun isRootReadOnlyPath(path: String): Boolean {
            val clean = path.trim().replace('\\', '/').trimEnd('/').ifEmpty { "/" }
            if (clean == "/") return true
            val roRoots = listOf("/system", "/vendor", "/etc", "/proc")
            return roRoots.any { root -> clean == root || clean.startsWith("$root/") }
        }

        /**
         * Pure-JVM FAB writability rule for the Files browser.
         */
        fun canWriteCurrentDir(
            path: String?,
            hasAllFilesAccess: Boolean,
            adbConnected: Boolean,
            isRootReadOnly: Boolean,
            isRestricted0711: Boolean,
            isSafWritable: Boolean
        ): Boolean {
            if (path.isNullOrBlank()) return false
            if (isRootReadOnly || isRestricted0711) return false
            val clean = path.trim().replace('\\', '/').trimEnd('/').ifEmpty { "/" }
            if (clean.startsWith("content://")) return isSafWritable
            if (isRootReadOnlyPath(clean) || isRestricted0711Parent(clean)) return false
            if (clean == "/storage/emulated/0/Android/data" ||
                clean.startsWith("/storage/emulated/0/Android/data/") ||
                clean == "/storage/emulated/0/Android/obb" ||
                clean.startsWith("/storage/emulated/0/Android/obb/")
            ) {
                return adbConnected
            }
            return hasAllFilesAccess || adbConnected
        }
    }
}
