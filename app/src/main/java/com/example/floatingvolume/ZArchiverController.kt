package com.example.floatingvolume

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.MimeTypeMap
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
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

/**
 * Zero-dependency Files & Archive Manager controller for Storage Hub sub-tab 2.
 * Uses Android's built-in DocumentsContract (zero androidx.documentfile dependency),
 * PureArchiveEngine (java.util.zip.* + pure Kotlin), and LocalAdbEngine (UID 2000)
 * for binary-safe access to /storage/emulated/0/Android/data and /Android/obb.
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
    private val onOpenAdbTab: () -> Unit = {}
) {

    enum class SourceMode {
        APP_STORAGE,
        SAF_TREE,
        ADB_DATA,
        ADB_OBB
    }

    enum class SortField {
        NAME,
        SIZE,
        DATE
    }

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
        val isReadOnlyHeader: Boolean = false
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
        val items: List<BrowserItem>
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "FerriteFilesIo").apply { isDaemon = true }
    }
    private val activeDialogs = CopyOnWriteArrayList<Dialog>()
    private val isDetached = AtomicBoolean(false)
    private val isBusy = AtomicBoolean(false)
    private val cancelOpFlag = AtomicBoolean(false)

    private var isDark = true
    private var uiBuilt = false
    private var sourceMode: SourceMode = SourceMode.APP_STORAGE
    private var sortField: SortField = SortField.NAME
    private var sortAscending: Boolean = true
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

    // UI references
    private val themedCards = mutableListOf<View>()
    private val themedSubCards = mutableListOf<View>()
    private val themedPrimaryTexts = mutableListOf<TextView>()
    private val themedMutedTexts = mutableListOf<TextView>()
    private val themedSecondaryButtons = mutableListOf<Button>()

    private lateinit var rootPillScrollView: HorizontalScrollView
    private lateinit var sortPillScrollView: HorizontalScrollView
    private lateinit var btnSourceAppStorage: Button
    private lateinit var btnSourceAdbData: Button
    private lateinit var btnSourceAdbObb: Button
    private lateinit var btnSourceSafAdd: Button
    private lateinit var btnSourceOpenFile: Button
    private lateinit var safBookmarksRow: LinearLayout
    private lateinit var btnSortName: Button
    private lateinit var btnSortSize: Button
    private lateinit var btnSortDate: Button
    private lateinit var tvBreadcrumb: TextView
    private lateinit var tvStatusBanner: TextView
    private lateinit var progressContainer: LinearLayout
    private lateinit var progressBar: ProgressBar
    private lateinit var tvProgressText: TextView
    private lateinit var btnCancelProgress: Button
    private lateinit var btnNavUp: Button
    private lateinit var btnNewFolder: Button
    private lateinit var btnCopyInAdb: Button
    private lateinit var btnSelectAll: Button
    private lateinit var btnCompressSelected: Button
    private lateinit var btnDeleteSelected: Button
    private lateinit var listContainer: LinearLayout

    fun attach() {
        isDetached.set(false)
        isDark = isDarkThemeProvider()
        if (!uiBuilt) {
            buildUi()
            uiBuilt = true
        }
        applyTheme(isDark)
        if (currentFrame == null) {
            openAppStorageRoot()
        } else {
            refreshCurrentDirectory()
        }
    }

    fun refresh() {
        if (!uiBuilt || isDetached.get()) return
        renderSafBookmarkChips()
        if (isCurrentAdbMode()) {
            refreshCurrentDirectory()
        } else {
            updateActionStates()
        }
    }

    fun applyTheme(dark: Boolean) {
        isDark = dark
        if (!uiBuilt) return

        val cardBg = if (dark) "#0E0E12" else "#FFFFFF"
        val cardStroke = if (dark) "#1E1E26" else "#E2E8F0"
        val subBg = if (dark) "#16161D" else "#F1F5F9"
        val subStroke = if (dark) "#23232E" else "#CBD5E1"
        val textPrimary = Color.parseColor(if (dark) "#F2F2F5" else "#0F172A")
        val textMuted = Color.parseColor(if (dark) "#8A8A98" else "#475569")

        themedCards.forEach { v ->
            val pL = v.paddingLeft; val pT = v.paddingTop; val pR = v.paddingRight; val pB = v.paddingBottom
            v.background = makeRoundedBg(cardBg, cardStroke, 16f)
            v.setPadding(pL, pT, pR, pB)
        }
        themedSubCards.forEach { v ->
            val pL = v.paddingLeft; val pT = v.paddingTop; val pR = v.paddingRight; val pB = v.paddingBottom
            v.background = makeRoundedBg(subBg, subStroke, 12f)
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

        stylePillButton(btnSourceAppStorage, sourceMode == SourceMode.APP_STORAGE)
        stylePillButton(btnSourceAdbData, sourceMode == SourceMode.ADB_DATA, accentHex = "#0D9488")
        stylePillButton(btnSourceAdbObb, sourceMode == SourceMode.ADB_OBB, accentHex = "#0D9488")
        stylePillButton(btnSourceSafAdd, sourceMode == SourceMode.SAF_TREE, accentHex = "#0891B2")
        stylePillButton(btnSourceOpenFile, false, accentHex = "#4F46E5")

        stylePillButton(btnSortName, sortField == SortField.NAME)
        stylePillButton(btnSortSize, sortField == SortField.SIZE)
        stylePillButton(btnSortDate, sortField == SortField.DATE)
        btnSortName.text = sortLabel(SortField.NAME, "Name")
        btnSortSize.text = sortLabel(SortField.SIZE, "Size")
        btnSortDate.text = sortLabel(SortField.DATE, "Date")

        btnCancelProgress.background = makeRoundedBg("#991B1B", "#EF4444", 10f)
        btnCancelProgress.setTextColor(Color.WHITE)
        btnCompressSelected.background = makeRoundedBg(
            if (selectedIds.isNotEmpty()) "#2563EB" else if (dark) "#16161D" else "#E2E8F0",
            if (selectedIds.isNotEmpty()) "#3B82F6" else if (dark) "#262D40" else "#CBD5E1",
            10f
        )
        btnCompressSelected.setTextColor(if (selectedIds.isNotEmpty()) Color.WHITE else textMuted)

        btnDeleteSelected.background = makeRoundedBg(
            if (selectedIds.isNotEmpty()) "#991B1B" else if (dark) "#1E1618" else "#FEE2E2",
            if (selectedIds.isNotEmpty()) "#EF4444" else if (dark) "#3A2226" else "#FCA5A5",
            10f
        )
        btnDeleteSelected.setTextColor(
            if (selectedIds.isNotEmpty()) Color.WHITE else Color.parseColor(if (dark) "#FCA5A5" else "#991B1B")
        )

        renderSafBookmarkChips()
        renderFileRows()
    }

    fun isPointInsideInteractiveHorizontal(rawX: Int, rawY: Int): Boolean {
        if (!uiBuilt) return false
        fun hit(v: View): Boolean {
            if (v.visibility != View.VISIBLE) return false
            val r = Rect()
            return v.getGlobalVisibleRect(r) && r.contains(rawX, rawY)
        }
        return hit(rootPillScrollView) || hit(sortPillScrollView)
    }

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
        runCompressOperation(req.items, req.format, outputUri = uri, outputFile = null)
    }

    fun detach() {
        isDetached.set(true)
        cancelOpFlag.set(true)
        pendingCompress = null
        pendingSafExtractArchive = null
        pendingSafCopyOutItem = null
        pendingAdbImportDestDir = null
        clearKeepScreenOn()
        activeDialogs.forEach { d -> runCatching { if (d.isShowing) d.dismiss() } }
        activeDialogs.clear()
        cleanupAdbStageDir()
        runCatching { ioExecutor.shutdownNow() }
    }

    private fun buildUi() {
        hostContainer.removeAllViews()
        themedCards.clear()
        themedSubCards.clear()
        themedPrimaryTexts.clear()
        themedMutedTexts.clear()
        themedSecondaryButtons.clear()

        // CARD 1: Header & Sources
        val headerCard = createCard()
        hostContainer.addView(headerCard)

        val title = TextView(activity).apply {
            text = "Files & Archive Manager"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(null, Typeface.BOLD)
        }
        themedPrimaryTexts.add(title)
        headerCard.addView(title)

        val sub = TextView(activity).apply {
            text = "Pure Kotlin + DocumentsContract + Wireless ADB UID 2000 for Android/data & Android/obb. Native ZIP, GZIP, TAR & TAR.GZ with Zip-Slip, symlink & encryption guards."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(4), 0, dp(10))
        }
        themedMutedTexts.add(sub)
        headerCard.addView(sub)

        rootPillScrollView = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            tag = "zarchive_interactive_horizontal"
        }
        val rootPillRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        btnSourceAppStorage = createPillButton("App Storage") { openAppStorageRoot() }
        btnSourceAdbData = createPillButton("Android/data") { openAdbRoot(SourceMode.ADB_DATA) }
        btnSourceAdbObb = createPillButton("Android/obb") { openAdbRoot(SourceMode.ADB_OBB) }
        btnSourceSafAdd = createPillButton("SAF (+ Add)") {
            pendingSafExtractArchive = null
            pendingSafCopyOutItem = null
            onPickTreeUri()
        }
        btnSourceOpenFile = createPillButton("Open File…") {
            pendingAdbImportDestDir = null
            onPickSingleFileUri()
        }

        rootPillRow.addView(btnSourceAppStorage, wrapWithEnd(dp(6)))
        rootPillRow.addView(btnSourceAdbData, wrapWithEnd(dp(6)))
        rootPillRow.addView(btnSourceAdbObb, wrapWithEnd(dp(6)))
        rootPillRow.addView(btnSourceSafAdd, wrapWithEnd(dp(6)))
        rootPillRow.addView(btnSourceOpenFile, wrapWithEnd(0))
        rootPillScrollView.addView(rootPillRow)
        headerCard.addView(rootPillScrollView, matchWrap(bottom = dp(8)))

        safBookmarksRow = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        headerCard.addView(safBookmarksRow, matchWrap(bottom = dp(4)))

        tvStatusBanner = TextView(activity).apply {
            text = lastLoadedStatus
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(0, dp(4), 0, 0)
        }
        themedMutedTexts.add(tvStatusBanner)
        headerCard.addView(tvStatusBanner)

        // Progress card (shown during active file/archive I/O)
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
            minWidth = dp(76)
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
        progressContainer.addView(progRow, matchWrap())
        headerCard.addView(progressContainer, matchWrap(top = dp(8)))

        // CARD 2: Directory Browser & Actions
        val browserCard = createCard(topMargin = dp(12))
        hostContainer.addView(browserCard)

        tvBreadcrumb = TextView(activity).apply {
            text = "App Storage"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.START
            setPadding(0, 0, 0, dp(8))
        }
        themedPrimaryTexts.add(tvBreadcrumb)
        browserCard.addView(tvBreadcrumb)

        sortPillScrollView = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            tag = "zarchive_interactive_horizontal"
        }
        val sortRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        btnSortName = createPillButton("Name ↑") { toggleSort(SortField.NAME) }
        btnSortSize = createPillButton("Size") { toggleSort(SortField.SIZE) }
        btnSortDate = createPillButton("Date") { toggleSort(SortField.DATE) }
        btnNavUp = createSecondaryButton("Up") { navigateUp() }
        btnNewFolder = createSecondaryButton("+ Folder") { promptNewFolder() }
        btnCopyInAdb = createSecondaryButton("+ Copy In") { promptCopyInToCurrentAdbDir() }
        btnCopyInAdb.visibility = View.GONE
        sortRow.addView(btnSortName, wrapWithEnd(dp(6)))
        sortRow.addView(btnSortSize, wrapWithEnd(dp(6)))
        sortRow.addView(btnSortDate, wrapWithEnd(dp(8)))
        sortRow.addView(btnNavUp, wrapWithEnd(dp(6)))
        sortRow.addView(btnNewFolder, wrapWithEnd(dp(6)))
        sortRow.addView(btnCopyInAdb, wrapWithEnd(0))
        sortPillScrollView.addView(sortRow)
        browserCard.addView(sortPillScrollView, matchWrap(bottom = dp(8)))

        val batchRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        btnSelectAll = createSecondaryButton("Select All") { toggleSelectAll() }
        btnCompressSelected = Button(activity).apply {
            isAllCaps = false
            text = "Compress To…"
            minHeight = dp(48)
            minWidth = 0
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { openCompressDialog() }
        }
        btnDeleteSelected = Button(activity).apply {
            isAllCaps = false
            text = "Delete"
            minHeight = dp(48)
            minWidth = 0
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { confirmDeleteSelected() }
        }
        batchRow.addView(btnSelectAll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f).apply { marginEnd = dp(6) })
        batchRow.addView(btnCompressSelected, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f).apply { marginEnd = dp(6) })
        batchRow.addView(btnDeleteSelected, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.85f))
        browserCard.addView(batchRow, matchWrap(bottom = dp(10)))

        listContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        browserCard.addView(listContainer, matchWrap())
    }

    private fun openAppStorageRoot() {
        sourceMode = SourceMode.APP_STORAGE
        lastAdbGateMessage = null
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
                localFile = workspace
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
                    localFile = modelsDir
                )
            )
        }
        currentItems = entries
        tvBreadcrumb.text = "App Storage" + if (modelsDir == null) " (Core: Workspace only)" else ""
        setStatus("${entries.size} app storage root(s) ready")
        applyTheme(isDark)
        updateActionStates()
    }

    private fun openAdbRoot(mode: SourceMode) {
        val rootPath = if (mode == SourceMode.ADB_DATA) {
            LocalAdbEngine.ANDROID_DATA_ROOT
        } else {
            LocalAdbEngine.ANDROID_OBB_ROOT
        }
        val label = if (mode == SourceMode.ADB_DATA) "Android/data" else "Android/obb"
        sourceMode = mode
        backStack.clear()
        selectedIds.clear()
        currentFrame = NavFrame(mode = mode, label = label, adbPath = rootPath)
        refreshCurrentDirectory()
    }

    private fun openSafTreeRoot(treeUri: Uri, label: String) {
        val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
        if (docId == null) {
            Toast.makeText(activity, "Invalid SAF folder URI", Toast.LENGTH_SHORT).show()
            return
        }
        sourceMode = SourceMode.SAF_TREE
        lastAdbGateMessage = null
        backStack.clear()
        selectedIds.clear()
        currentFrame = NavFrame(mode = SourceMode.SAF_TREE, label = label, treeUri = treeUri, documentId = docId)
        refreshCurrentDirectory()
    }

    private fun navigateInto(item: BrowserItem) {
        val frame = currentFrame ?: return
        if (item.isSymlink) {
            Toast.makeText(activity, "Symlink blocked for confinement safety", Toast.LENGTH_SHORT).show()
            return
        }
        when {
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
                val confined = LocalAdbEngine.confineAndroidDataOrObbPath(item.adbPath)
                if (confined == null) {
                    Toast.makeText(activity, "Blocked unsafe path outside Android/data or Android/obb", Toast.LENGTH_SHORT).show()
                    return
                }
                backStack.add(frame)
                selectedIds.clear()
                currentFrame = NavFrame(mode = frame.mode, label = item.name, adbPath = confined)
                refreshCurrentDirectory()
            }
        }
    }

    private fun navigateUp() {
        if (backStack.isEmpty()) {
            openAppStorageRoot()
            return
        }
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

    private fun refreshCurrentDirectory() {
        val frame = currentFrame ?: return
        if (frame.mode == SourceMode.APP_STORAGE && frame.localDir == null) {
            openAppStorageRoot()
            return
        }
        if (frame.mode == SourceMode.ADB_DATA || frame.mode == SourceMode.ADB_OBB) {
            val gate = getAdbUnavailableReason()
            if (gate != null) {
                currentItems = emptyList()
                selectedIds.clear()
                lastAdbGateMessage = gate
                tvBreadcrumb.text = buildBreadcrumbText()
                setStatus("UID 2000 Wireless ADB required")
                applyTheme(isDark)
                updateActionStates()
                return
            }
            lastAdbGateMessage = null
        } else {
            lastAdbGateMessage = null
        }

        setStatus("Loading folder…")
        ioExecutor.execute {
            var errorNote: String? = null
            val loaded = when (frame.mode) {
                SourceMode.APP_STORAGE -> loadLocalChildren(frame.localDir!!)
                SourceMode.SAF_TREE -> loadSafChildren(frame.treeUri!!, frame.documentId!!)
                SourceMode.ADB_DATA, SourceMode.ADB_OBB -> {
                    val res = loadAdbChildren(frame.adbPath!!)
                    errorNote = res.second
                    res.first
                }
            }
            if (isDetached.get()) return@execute
            mainHandler.post {
                if (isDetached.get()) return@post
                currentItems = sortItems(loaded)
                selectedIds.retainAll(currentItems.map { it.id }.toSet())
                tvBreadcrumb.text = buildBreadcrumbText()
                if (errorNote != null) {
                    setStatus(errorNote!!)
                } else {
                    val suffix = if (isCurrentAdbMode()) "UID 2000" else "free ${formatBytes(queryAvailableBytes())}"
                    setStatus("${currentItems.size} item(s) • $suffix")
                }
                applyTheme(isDark)
                updateActionStates()
            }
        }
    }

    private fun getAdbUnavailableReason(): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return "Android 12+ (API 31+) is required for Wireless ADB UID 2000 access to Android/data and Android/obb."
        }
        val engine = localAdbEngineProvider()
        if (engine == null || !engine.isConnected()) {
            return "UID 2000 Wireless ADB is disconnected. Pair and connect in the ADB tab to browse, copy, extract, and compress files inside Android/data and Android/obb."
        }
        return null
    }

    private fun isCurrentAdbMode(): Boolean =
        sourceMode == SourceMode.ADB_DATA || sourceMode == SourceMode.ADB_OBB

    private fun loadAdbChildren(rawDir: String): Pair<List<BrowserItem>, String?> {
        val engine = localAdbEngineProvider() ?: return emptyList<BrowserItem>() to "Local ADB engine unavailable"
        if (!engine.isConnected()) return emptyList<BrowserItem>() to "Local ADB disconnected"
        val safeDir = LocalAdbEngine.confineAndroidDataOrObbPath(rawDir)
            ?: return emptyList<BrowserItem>() to "Blocked path outside Android/data or Android/obb"
        val cmd = LocalAdbEngine.buildToyboxListCommand(safeDir)
        val res = engine.executeShellV2(cmd, timeoutMs = 20_000L)
        if (res.errorMessage != null) {
            return emptyList<BrowserItem>() to "ADB error: ${res.errorMessage}"
        }
        if (res.timedOut) {
            return emptyList<BrowserItem>() to "ADB directory listing timed out"
        }
        val entries = LocalAdbEngine.parseToyboxStatListing(res.stdout, safeDir)
        val items = entries.map { entry ->
            BrowserItem(
                id = "adb:${entry.fullPath}",
                name = entry.name,
                isDirectory = entry.isDirectory,
                sizeBytes = entry.sizeBytes,
                lastModifiedMs = entry.lastModifiedMs,
                mimeType = if (entry.isDirectory) "inode/directory" else guessMimeType(entry.name, null),
                adbPath = entry.fullPath,
                isSymlink = entry.isSymlink
            )
        }
        val err = if (res.exitCode != 0 && items.isEmpty() && res.stderr.isNotBlank()) {
            "Shell note: ${res.stderr.trim().take(120)}"
        } else null
        return items to err
    }

    private fun loadLocalChildren(dir: File): List<BrowserItem> {
        val list = dir.listFiles() ?: return emptyList()
        return list.map { f ->
            BrowserItem(
                id = "file:${f.absolutePath}",
                name = f.name,
                isDirectory = f.isDirectory,
                sizeBytes = if (f.isFile) f.length() else 0L,
                lastModifiedMs = f.lastModified(),
                mimeType = if (f.isDirectory) "inode/directory" else guessMimeType(f.name, null),
                localFile = f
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
        safBookmarksRow.removeAllViews()
        val bookmarks = loadSafBookmarks()
        if (bookmarks.isEmpty()) return
        val hint = TextView(activity).apply {
            text = "Saved SAF Folders (device-local, excluded from backups):"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.parseColor(if (isDark) "#8A8A98" else "#475569"))
            setPadding(0, 0, 0, dp(4))
        }
        safBookmarksRow.addView(hint)
        bookmarks.forEach { bm ->
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(4), dp(6), dp(4))
                background = makeRoundedBg(if (isDark) "#16161D" else "#F1F5F9", if (isDark) "#262D40" else "#CBD5E1", 10f)
            }
            val openBtn = Button(activity).apply {
                isAllCaps = false
                text = bm.label
                minHeight = dp(48)
                minWidth = 0
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                background = null
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(Color.parseColor(if (isDark) "#00E5FF" else "#0284C7"))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener { openSafTreeRoot(Uri.parse(bm.treeUri), bm.label) }
            }
            val rmBtn = Button(activity).apply {
                isAllCaps = false
                text = "Remove"
                minHeight = dp(48)
                minWidth = dp(64)
                background = null
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(Color.parseColor(if (isDark) "#FCA5A5" else "#B91C1C"))
                setOnClickListener {
                    removeSafBookmark(bm.treeUri)
                    renderSafBookmarkChips()
                }
            }
            row.addView(openBtn)
            row.addView(rmBtn)
            safBookmarksRow.addView(row, matchWrap(bottom = dp(6)))
        }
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
            text = "Wireless ADB Required (UID 2000)"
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

    private fun renderFileRows() {
        listContainer.removeAllViews()
        val gateMsg = lastAdbGateMessage
        if (isCurrentAdbMode() && gateMsg != null) {
            renderAdbGateCard(gateMsg)
            return
        }
        if (currentItems.isEmpty()) {
            val empty = TextView(activity).apply {
                text = if (isCurrentAdbMode()) {
                    "Empty folder. Tap + Folder or + Copy In to add files."
                } else {
                    "Empty folder. Tap + Folder or extract/open an archive."
                }
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(Color.parseColor(if (isDark) "#8A8A98" else "#475569"))
                setPadding(dp(8), dp(16), dp(8), dp(16))
            }
            listContainer.addView(empty)
            return
        }

        val textPrimary = Color.parseColor(if (isDark) "#F2F2F5" else "#0F172A")
        val textMuted = Color.parseColor(if (isDark) "#8A8A98" else "#475569")
        val subBg = if (isDark) "#16161D" else "#F1F5F9"
        val subStroke = if (isDark) "#23232E" else "#CBD5E1"
        val selStroke = "#00E5FF"
        val canSelectHere = !(sourceMode == SourceMode.APP_STORAGE && currentFrame?.localDir == null)

        currentItems.forEach { item ->
            val selected = selectedIds.contains(item.id)
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(52)
                setPadding(dp(8), dp(6), dp(10), dp(6))
                background = makeRoundedBg(subBg, if (selected) selStroke else subStroke, 12f)
            }
            if (canSelectHere && !item.isSymlink) {
                val cb = CheckBox(activity).apply {
                    isChecked = selected
                    minWidth = dp(48)
                    minHeight = dp(48)
                    setOnCheckedChangeListener { _, isChecked ->
                        if (isChecked) selectedIds.add(item.id) else selectedIds.remove(item.id)
                        updateActionStates()
                        row.background = makeRoundedBg(subBg, if (isChecked) selStroke else subStroke, 12f)
                    }
                }
                row.addView(cb)
            }

            val badge = when {
                item.isSymlink -> "[LINK]"
                item.isDirectory -> "[DIR]"
                PureArchiveEngine.isInstallablePackageName(item.name) -> "[APK]"
                PureArchiveEngine.isArchiveExtension(item.name) -> "[ARC]"
                else -> "[FILE]"
            }
            val meta = if (item.isDirectory) {
                formatShortDate(item.lastModifiedMs)
            } else {
                val sz = if (item.sizeBytes >= 0L) formatBytes(item.sizeBytes) else "size?"
                val symTag = if (item.isSymlink) " • symlink (locked)" else ""
                "$sz • ${formatShortDate(item.lastModifiedMs)}$symTag"
            }
            val textCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setPadding(dp(4), 0, dp(4), 0)
                isClickable = true
                isFocusable = true
                minimumHeight = dp(48)
                gravity = Gravity.CENTER_VERTICAL
                setOnClickListener { onItemTapped(item) }
            }
            val nameTv = TextView(activity).apply {
                text = "$badge ${item.name}"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTypeface(null, if (item.isDirectory) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(textPrimary)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.MIDDLE
            }
            val metaTv = TextView(activity).apply {
                text = meta
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.MONOSPACE
                fontFeatureSettings = "tnum"
                setTextColor(textMuted)
            }
            textCol.addView(nameTv)
            textCol.addView(metaTv)
            row.addView(textCol)
            listContainer.addView(row, matchWrap(bottom = dp(6)))
        }
    }

    private fun onItemTapped(item: BrowserItem) {
        if (item.isSymlink) {
            Toast.makeText(activity, "Symlinks are read-only and cannot be traversed or modified", Toast.LENGTH_SHORT).show()
            return
        }
        if (item.isDirectory) {
            navigateInto(item)
            return
        }
        if (PureArchiveEngine.isInstallablePackageName(item.name)) {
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
                return
            }
        }
        showItemActionsDialog(item)
    }

    private fun showItemActionsDialog(item: BrowserItem) {
        val options = mutableListOf<String>()
        val isArchiveLike = PureArchiveEngine.isArchiveExtension(item.name)
        val isAdbItem = item.adbPath != null
        val isRootMenu = sourceMode == SourceMode.APP_STORAGE && currentFrame?.localDir == null
        val canMutate = !isRootMenu && !item.isSymlink &&
            (!isAdbItem || LocalAdbEngine.canDeleteOrRenameAndroidDataOrObbPath(item.adbPath!!))

        if (isArchiveLike) {
            options.add("Inspect Contents")
            options.add("Test Integrity")
            options.add("Extract to App Workspace")
            options.add("Extract to SAF Folder…")
            if (isAdbConnected()) {
                options.add("Extract to ADB Folder…")
            }
        }
        if (isAdbItem && !item.isDirectory) {
            options.add("Copy to App Workspace")
            options.add("Copy to SAF Folder…")
        } else if (!isAdbItem && !item.isDirectory && isAdbConnected()) {
            options.add("Copy to ADB Folder…")
        }
        options.add("Compress To…")
        if (!item.isDirectory) {
            options.add("Open with External App")
        }
        if (canMutate) {
            options.add("Rename")
            options.add("Delete")
        }

        val dialog = AlertDialog.Builder(activity)
            .setTitle(item.name)
            .setItems(options.toTypedArray()) { _, which ->
                when (options[which]) {
                    "Inspect Contents" -> inspectArchive(item)
                    "Test Integrity" -> testArchiveIntegrity(item)
                    "Extract to App Workspace" -> extractArchiveToWorkspace(item)
                    "Extract to SAF Folder…" -> {
                        pendingSafExtractArchive = item
                        pendingSafCopyOutItem = null
                        onPickTreeUri()
                    }
                    "Extract to ADB Folder…" -> promptExtractToAdbFolder(item)
                    "Copy to App Workspace" -> copyOutAdbToWorkspace(item)
                    "Copy to SAF Folder…" -> {
                        pendingSafCopyOutItem = item
                        pendingSafExtractArchive = null
                        onPickTreeUri()
                    }
                    "Copy to ADB Folder…" -> promptCopyItemToAdbFolder(item)
                    "Compress To…" -> openCompressDialog(singleOverride = listOf(item))
                    "Open with External App" -> openWithExternalApp(item)
                    "Rename" -> promptRenameItem(item)
                    "Delete" -> confirmDeleteItems(listOf(item))
                }
            }
            .setNegativeButton("Close", null)
            .create()
        trackAndShowDialog(dialog)
    }

    private fun inspectArchive(item: BrowserItem) {
        if (!startBusy("Inspecting ${item.name}…")) return
        ioExecutor.execute {
            val result = withArchiveSourceFile(item) { streamProvider ->
                PureArchiveEngine.listEntries(
                    streamProvider = streamProvider,
                    fileName = item.name,
                    maxEntries = 1000
                )
            }
            finishBusyOnMain {
                if (result == null) return@finishBusyOnMain
                if (result.isEncrypted) {
                    showExternalFallbackDialog(
                        title = "Encrypted ZIP",
                        body = PureArchiveEngine.ENCRYPTED_ZIP_MESSAGE,
                        item = item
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
                    .append(" • Entries: ").append(result.entries.size)
                if (result.truncated) lines.append("+")
                lines.append("\nTotal declared: ").append(formatBytes(result.totalDeclaredBytes))
                if (result.skippedLinkCount > 0) {
                    lines.append("\nLinks skipped safely on extract: ").append(result.skippedLinkCount)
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
                val builder = AlertDialog.Builder(activity)
                    .setTitle(item.name)
                    .setMessage(lines.toString())
                    .setPositiveButton("Extract Workspace") { _, _ -> extractArchiveToWorkspace(item) }
                    .setNeutralButton("Test Integrity") { _, _ -> testArchiveIntegrity(item) }
                    .setNegativeButton("Close", null)
                trackAndShowDialog(builder.create())
            }
        }
    }

    private fun testArchiveIntegrity(item: BrowserItem) {
        if (!startBusy("Testing ${item.name}…")) return
        var lastTick = 0L
        ioExecutor.execute {
            val res = withArchiveSourceFile(item) { streamProvider ->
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
            finishBusyOnMain {
                if (res != null) handleOperationResult(res, item)
            }
        }
    }

    private fun extractArchiveToWorkspace(item: BrowserItem) {
        if (!startBusy("Extracting ${item.name}…")) return
        val baseName = item.name.substringBeforeLast('.').ifBlank { "extracted" }.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val destDir = File(getWorkspaceDir(), baseName)
        var lastTick = 0L
        ioExecutor.execute {
            val avail = queryAvailableBytes()
            val res = withArchiveSourceFile(item) { streamProvider ->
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
            finishBusyOnMain {
                if (res != null) {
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
        val defaultDest = if (isCurrentAdbMode() && currentFrame?.adbPath != null) {
            currentFrame!!.adbPath!!
        } else {
            LocalAdbEngine.ANDROID_DATA_ROOT
        }
        val input = EditText(activity).apply {
            setText(defaultDest)
            hint = "/storage/emulated/0/Android/data/<pkg>/files"
            minHeight = dp(48)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle("Extract to ADB Folder")
            .setMessage("Enter a target path strictly inside Android/data/ or Android/obb/.")
            .setView(input)
            .setPositiveButton("Extract") { _, _ ->
                val raw = input.text?.toString()?.trim().orEmpty()
                val confined = LocalAdbEngine.confineAndroidDataOrObbPath(raw)
                if (confined == null) {
                    Toast.makeText(activity, "Path must stay inside Android/data or Android/obb", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                startExtractToAdbFolder(item, confined)
            }
            .setNegativeButton("Cancel", null)
            .create()
        trackAndShowDialog(dialog)
    }

    private fun startExtractToAdbFolder(item: BrowserItem, targetRootRaw: String) {
        val engine = localAdbEngineProvider()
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
        val engine = localAdbEngineProvider()
        if (engine == null || !engine.isConnected()) {
            Toast.makeText(activity, "Connect Local ADB first", Toast.LENGTH_SHORT).show()
            return
        }
        val srcPath = item.adbPath?.let { LocalAdbEngine.confineAndroidDataOrObbPath(it) } ?: return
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
        val engine = localAdbEngineProvider()
        if (engine == null || !engine.isConnected()) {
            Toast.makeText(activity, "Connect Local ADB first", Toast.LENGTH_SHORT).show()
            return
        }
        val srcPath = item.adbPath?.let { LocalAdbEngine.confineAndroidDataOrObbPath(it) } ?: return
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
        val options = arrayOf("Pick File via SAF…", "Pick from App Workspace…")
        val dialog = AlertDialog.Builder(activity)
            .setTitle("Copy In to ${frame.label}")
            .setItems(options) { _, idx ->
                if (idx == 0) {
                    pendingAdbImportDestDir = destDir
                    onPickSingleFileUri()
                } else {
                    promptPickWorkspaceFileForAdbCopy(destDir)
                }
            }
            .setNegativeButton("Cancel", null)
            .create()
        trackAndShowDialog(dialog)
    }

    private fun promptPickWorkspaceFileForAdbCopy(destDir: String) {
        val wsFiles = getWorkspaceDir().listFiles()?.filter { it.isFile }?.sortedBy { it.name.lowercase(Locale.ROOT) }.orEmpty()
        if (wsFiles.isEmpty()) {
            Toast.makeText(activity, "App Workspace has no files yet", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = wsFiles.map { "${it.name} (${formatBytes(it.length())})" }.toTypedArray()
        val dialog = AlertDialog.Builder(activity)
            .setTitle("Copy from Workspace")
            .setItems(labels) { _, which ->
                val f = wsFiles[which]
                if (!PureArchiveEngine.validatePathSegment(f.name)) return@setItems
                val destPath = "$destDir/${f.name}"
                startCopyInStreamToAdb(f.name, f.length(), destPath) { f.inputStream() }
            }
            .setNegativeButton("Cancel", null)
            .create()
        trackAndShowDialog(dialog)
    }

    private fun promptCopyItemToAdbFolder(item: BrowserItem) {
        val input = EditText(activity).apply {
            setText(LocalAdbEngine.ANDROID_DATA_ROOT + "/")
            hint = "/storage/emulated/0/Android/data/<pkg>/files"
            minHeight = dp(48)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle("Copy ${item.name} to ADB")
            .setMessage("Enter target folder inside Android/data/ or Android/obb/.")
            .setView(input)
            .setPositiveButton("Copy") { _, _ ->
                val dirRaw = input.text?.toString()?.trim()?.trimEnd('/').orEmpty()
                if (!PureArchiveEngine.validatePathSegment(item.name)) {
                    Toast.makeText(activity, "Invalid filename", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val destPath = LocalAdbEngine.confineAndroidDataOrObbPath("$dirRaw/${item.name}")
                if (destPath == null || LocalAdbEngine.isAndroidDataOrObbRoot(destPath)) {
                    Toast.makeText(activity, "Destination must be inside Android/data/ or Android/obb/", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                startCopyInStreamToAdb(item.name, item.sizeBytes, destPath) { openItemInputStream(item) }
            }
            .setNegativeButton("Cancel", null)
            .create()
        trackAndShowDialog(dialog)
    }

    private fun startCopyInStreamToAdb(
        label: String,
        totalBytes: Long,
        destPath: String,
        streamProvider: () -> InputStream
    ) {
        val engine = localAdbEngineProvider()
        if (engine == null || !engine.isConnected()) {
            Toast.makeText(activity, "Connect Local ADB first", Toast.LENGTH_SHORT).show()
            return
        }
        val safeDest = LocalAdbEngine.confineAndroidDataOrObbPath(destPath) ?: return
        if (LocalAdbEngine.isAndroidDataOrObbRoot(safeDest)) return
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
        engine: LocalAdbEngine,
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
        engine: LocalAdbEngine,
        srcStream: InputStream,
        safeDestPath: String,
        totalBytes: Long,
        label: String
    ): String? {
        val parentDir = safeDestPath.substringBeforeLast('/')
        if (parentDir.isEmpty() || LocalAdbEngine.confineAndroidDataOrObbPath(parentDir) == null) {
            return "Invalid destination parent directory"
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
        val engine = localAdbEngineProvider()
        if (engine == null || !engine.isConnected()) {
            finishBusyOnMain { Toast.makeText(activity, "Connect Local ADB first", Toast.LENGTH_SHORT).show() }
            return null
        }
        val safeSrc = LocalAdbEngine.confineAndroidDataOrObbPath(item.adbPath) ?: return null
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
        val engine = localAdbEngineProvider()
        if (engine == null || !engine.isConnected()) {
            Toast.makeText(activity, "Connect Local ADB first", Toast.LENGTH_SHORT).show()
            return
        }
        val safeSrc = item.adbPath?.let { LocalAdbEngine.confineAndroidDataOrObbPath(it) } ?: return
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
        val dialog = AlertDialog.Builder(activity)
            .setTitle("Compress ${targets.size} item(s) to…")
            .setItems(options.toTypedArray()) { _, idx ->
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
                val destDialog = AlertDialog.Builder(activity)
                    .setTitle("Save $suggested")
                    .setItems(arrayOf("Choose SAF Location…", "Save to App Workspace")) { _, destIdx ->
                        if (destIdx == 0) {
                            pendingCompress = PendingCompressRequest(fmt, targets)
                            onPickCreateArchiveUri(mime, suggested)
                        } else {
                            val outFile = File(getWorkspaceDir(), suggested)
                            runCompressOperation(targets, fmt, outputUri = null, outputFile = outFile)
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .create()
                trackAndShowDialog(destDialog)
            }
            .setNegativeButton("Cancel", null)
            .create()
        trackAndShowDialog(dialog)
    }

    private fun runCompressOperation(
        items: List<BrowserItem>,
        format: PureArchiveEngine.CreateFormat,
        outputUri: Uri?,
        outputFile: File?
    ) {
        if (!startBusy("Compressing ${items.size} item(s)…")) return
        var lastTick = 0L
        val stagedFiles = mutableListOf<File>()
        ioExecutor.execute {
            val sources = mutableListOf<PureArchiveEngine.ArchiveSourceItem>()
            val stageDir = getAdbStageDir()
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
                        PureArchiveEngine.CreateFormat.ZIP -> PureArchiveEngine.createZip(sources, out, cancelOpFlag, progress)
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
            val safePath = LocalAdbEngine.confineAndroidDataOrObbPath(item.adbPath) ?: return
            if (item.isDirectory) {
                out.add(PureArchiveEngine.ArchiveSourceItem(cleanPath, true, 0L, item.lastModifiedMs))
                val (children, _) = loadAdbChildren(safePath)
                children.filterNot { it.isSymlink }.forEach { child ->
                    collectArchiveSources(child, cleanPath, out, stageDir, stagedFiles)
                }
            } else {
                val engine = localAdbEngineProvider() ?: throw IOException("Local ADB disconnected")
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

    private fun handleOperationResult(res: PureArchiveEngine.ArchiveOperationResult, item: BrowserItem) {
        setStatus(res.message)
        if (res.errorCode == PureArchiveEngine.ErrorCode.ENCRYPTED_ZIP ||
            res.errorCode == PureArchiveEngine.ErrorCode.UNSUPPORTED_FORMAT
        ) {
            showExternalFallbackDialog(
                title = if (res.errorCode == PureArchiveEngine.ErrorCode.ENCRYPTED_ZIP) "Encrypted ZIP" else "Unsupported Format",
                body = res.message,
                item = item
            )
            return
        }
        Toast.makeText(activity, res.message, if (res.success) Toast.LENGTH_SHORT else Toast.LENGTH_LONG).show()
    }

    private fun showExternalFallbackDialog(title: String, body: String, item: BrowserItem) {
        val dialog = AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage(body)
            .setPositiveButton("Open with External App") { _, _ -> openWithExternalApp(item) }
            .setNegativeButton("Close", null)
            .create()
        trackAndShowDialog(dialog)
    }

    private fun promptNewFolder() {
        val frame = currentFrame ?: return
        if (frame.mode == SourceMode.APP_STORAGE && frame.localDir == null) {
            Toast.makeText(activity, "Open Workspace or a SAF folder first", Toast.LENGTH_SHORT).show()
            return
        }
        if (isCurrentAdbMode() && getAdbUnavailableReason() != null) {
            Toast.makeText(activity, "Connect Local ADB first", Toast.LENGTH_SHORT).show()
            return
        }
        val input = EditText(activity).apply {
            hint = "Folder name"
            minHeight = dp(48)
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle("New Folder")
            .setView(input)
            .setPositiveButton("Create") { _, _ ->
                val name = input.text?.toString()?.trim().orEmpty()
                if (!PureArchiveEngine.validatePathSegment(name)) {
                    Toast.makeText(activity, "Invalid folder name", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                ioExecutor.execute {
                    val ok = runCatching {
                        when (frame.mode) {
                            SourceMode.APP_STORAGE -> File(frame.localDir!!, name).mkdirs()
                            SourceMode.SAF_TREE -> {
                                val parentUri = DocumentsContract.buildDocumentUriUsingTree(frame.treeUri!!, frame.documentId!!)
                                DocumentsContract.createDocument(activity.contentResolver, parentUri, DocumentsContract.Document.MIME_TYPE_DIR, name) != null
                            }
                            SourceMode.ADB_DATA, SourceMode.ADB_OBB -> {
                                val engine = localAdbEngineProvider() ?: return@runCatching false
                                val parent = frame.adbPath ?: return@runCatching false
                                val newPath = LocalAdbEngine.confineAndroidDataOrObbPath("$parent/$name") ?: return@runCatching false
                                if (LocalAdbEngine.isAndroidDataOrObbRoot(newPath)) return@runCatching false
                                val res = engine.executeShellV2("mkdir -p ${LocalAdbEngine.shellSingleQuote(newPath)}", timeoutMs = 15_000L)
                                res.exitCode == 0
                            }
                        }
                    }.getOrDefault(false)
                    mainHandler.post {
                        if (!isDetached.get()) {
                            Toast.makeText(activity, if (ok) "Folder created" else "Could not create folder", Toast.LENGTH_SHORT).show()
                            refreshCurrentDirectory()
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .create()
        trackAndShowDialog(dialog)
    }

    private fun promptRenameItem(item: BrowserItem) {
        if (item.adbPath != null && !LocalAdbEngine.canDeleteOrRenameAndroidDataOrObbPath(item.adbPath)) {
            Toast.makeText(activity, "Cannot rename Android/data or Android/obb root folder", Toast.LENGTH_LONG).show()
            return
        }
        val input = EditText(activity).apply {
            setText(item.name)
            minHeight = dp(48)
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle("Rename")
            .setView(input)
            .setPositiveButton("Rename") { _, _ ->
                val newName = input.text?.toString()?.trim().orEmpty()
                if (!PureArchiveEngine.validatePathSegment(newName)) {
                    Toast.makeText(activity, "Invalid name", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                ioExecutor.execute {
                    val ok = runCatching {
                        when {
                            item.localFile != null -> item.localFile.renameTo(File(item.localFile.parentFile, newName))
                            item.documentUri != null -> DocumentsContract.renameDocument(activity.contentResolver, item.documentUri, newName) != null
                            item.adbPath != null -> {
                                val engine = localAdbEngineProvider() ?: return@runCatching false
                                if (!LocalAdbEngine.canDeleteOrRenameAndroidDataOrObbPath(item.adbPath)) return@runCatching false
                                val parent = item.adbPath.substringBeforeLast('/')
                                val dest = LocalAdbEngine.confineAndroidDataOrObbPath("$parent/$newName") ?: return@runCatching false
                                if (!LocalAdbEngine.canDeleteOrRenameAndroidDataOrObbPath(dest)) return@runCatching false
                                val res = engine.executeShellV2(
                                    "mv ${LocalAdbEngine.shellSingleQuote(item.adbPath)} ${LocalAdbEngine.shellSingleQuote(dest)}",
                                    timeoutMs = 15_000L
                                )
                                res.exitCode == 0
                            }
                            else -> false
                        }
                    }.getOrDefault(false)
                    mainHandler.post {
                        if (!isDetached.get()) {
                            Toast.makeText(activity, if (ok) "Renamed" else "Rename failed", Toast.LENGTH_SHORT).show()
                            refreshCurrentDirectory()
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .create()
        trackAndShowDialog(dialog)
    }

    private fun confirmDeleteSelected() {
        val targets = currentItems.filter { selectedIds.contains(it.id) }
        if (targets.isEmpty()) return
        confirmDeleteItems(targets)
    }

    private fun confirmDeleteItems(targets: List<BrowserItem>) {
        // Guard #1: hard-block deleting Android/data or Android/obb roots themselves.
        val blockedRoot = targets.any { it.adbPath != null && !LocalAdbEngine.canDeleteOrRenameAndroidDataOrObbPath(it.adbPath) }
        if (blockedRoot) {
            Toast.makeText(activity, "Blocked: cannot delete Android/data or Android/obb root folder", Toast.LENGTH_LONG).show()
            return
        }
        val safeTargets = targets.filterNot { it.isSymlink }
        if (safeTargets.isEmpty()) {
            Toast.makeText(activity, "No deletable items selected", Toast.LENGTH_SHORT).show()
            return
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle("Delete ${safeTargets.size} item(s)?")
            .setMessage("This action cannot be undone.")
            .setPositiveButton("Delete") { _, _ ->
                ioExecutor.execute {
                    var deleted = 0
                    safeTargets.forEach { item ->
                        val ok = runCatching {
                            when {
                                item.localFile != null -> item.localFile.deleteRecursively()
                                item.documentUri != null -> DocumentsContract.deleteDocument(activity.contentResolver, item.documentUri)
                                item.adbPath != null -> {
                                    val engine = localAdbEngineProvider() ?: return@runCatching false
                                    if (!LocalAdbEngine.canDeleteOrRenameAndroidDataOrObbPath(item.adbPath)) return@runCatching false
                                    val res = engine.executeShellV2(
                                        "rm -rf ${LocalAdbEngine.shellSingleQuote(item.adbPath)}",
                                        timeoutMs = 30_000L
                                    )
                                    res.exitCode == 0
                                }
                                else -> false
                            }
                        }.getOrDefault(false)
                        if (ok) deleted++
                    }
                    mainHandler.post {
                        if (!isDetached.get()) {
                            selectedIds.clear()
                            Toast.makeText(activity, "Deleted $deleted/${safeTargets.size} item(s)", Toast.LENGTH_SHORT).show()
                            refreshCurrentDirectory()
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .create()
        trackAndShowDialog(dialog)
    }

    private fun toggleSelectAll() {
        val selectable = currentItems.filterNot { it.isSymlink }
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

    private fun toggleSort(field: SortField) {
        if (sortField == field) {
            sortAscending = !sortAscending
        } else {
            sortField = field
            sortAscending = field == SortField.NAME
        }
        currentItems = sortItems(currentItems)
        applyTheme(isDark)
    }

    private fun sortItems(items: List<BrowserItem>): List<BrowserItem> {
        val comp = Comparator<BrowserItem> { a, b ->
            if (a.isDirectory != b.isDirectory) return@Comparator if (a.isDirectory) -1 else 1
            val raw = when (sortField) {
                SortField.NAME -> a.name.lowercase(Locale.ROOT).compareTo(b.name.lowercase(Locale.ROOT))
                SortField.SIZE -> a.sizeBytes.compareTo(b.sizeBytes)
                SortField.DATE -> a.lastModifiedMs.compareTo(b.lastModifiedMs)
            }
            if (sortAscending) raw else -raw
        }
        return items.sortedWith(comp)
    }

    private fun sortLabel(field: SortField, base: String): String {
        return if (sortField == field) "$base ${if (sortAscending) "↑" else "↓"}" else base
    }

    private fun startBusy(status: String): Boolean {
        if (!isBusy.compareAndSet(false, true)) {
            Toast.makeText(activity, "Wait for current file operation to finish", Toast.LENGTH_SHORT).show()
            return false
        }
        cancelOpFlag.set(false)
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        progressContainer.visibility = View.VISIBLE
        progressBar.isIndeterminate = true
        tvProgressText.text = status
        setStatus(status)
        updateActionStates()
        return true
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

    private fun updateActionStates() {
        val busy = isBusy.get()
        val atRootMenu = sourceMode == SourceMode.APP_STORAGE && currentFrame?.localDir == null
        val adbBlocked = isCurrentAdbMode() && lastAdbGateMessage != null
        btnNavUp.isEnabled = !busy && backStack.isNotEmpty()
        btnNewFolder.isEnabled = !busy && !atRootMenu && !adbBlocked
        btnCopyInAdb.visibility = if (isCurrentAdbMode()) View.VISIBLE else View.GONE
        btnCopyInAdb.isEnabled = !busy && isCurrentAdbMode() && !adbBlocked
        btnSelectAll.isEnabled = !busy && !atRootMenu && !adbBlocked && currentItems.any { !it.isSymlink }
        val selectableCount = currentItems.count { !it.isSymlink }
        btnSelectAll.text = if (selectedIds.size == selectableCount && selectableCount > 0) "Clear" else "Select All"
        btnCompressSelected.isEnabled = !busy && selectedIds.isNotEmpty()
        btnDeleteSelected.isEnabled = !busy && selectedIds.isNotEmpty()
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

    private fun isAdbConnected(): Boolean = localAdbEngineProvider()?.isConnected() == true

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
        val parts = backStack.map { it.label } + listOfNotNull(currentFrame?.label)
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

    private fun trackAndShowDialog(dialog: Dialog) {
        activeDialogs.add(dialog)
        dialog.setOnDismissListener { activeDialogs.remove(dialog) }
        dialog.show()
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
        const val PREF_SAF_BOOKMARKS_JSON = "zarchive_saf_bookmarks_json"
        private const val PROGRESS_THROTTLE_MS = 120L
    }
}
