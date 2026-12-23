package com.example.floatingvolume

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.media.MediaScannerConnection
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure-Kotlin whole-device Storage Space Analyzer:
 * - Top-level folder size breakdown
 * - Large Files (> 100 MB)
 * - Size-first duplicate detection (computes SHA-256 ONLY on exact byte-size collision groups!)
 * - Empty Folders batch cleanup (skipping all 8 protected critical roots)
 * - >= 120ms throttled progress + cooperative AtomicBoolean cancel
 * - Cache Cleaner shortcut ready for Wave 2
 */
class StorageSpaceAnalyzer(
    private val activity: Activity,
    private val isDarkThemeProvider: () -> Boolean,
    private val registerDialog: (Dialog) -> Unit,
    private val unregisterDialog: (Dialog) -> Unit,
    private val onOpenCacheCleaner: () -> Unit = {}
) {

    data class FileEntryMeta(
        val path: String,
        val name: String,
        val sizeBytes: Long,
        val lastModifiedMs: Long
    )

    data class FolderSizeSummary(
        val path: String,
        val name: String,
        val totalBytes: Long,
        val fileCount: Int
    )

    data class DuplicateGroup(
        val sizeBytes: Long,
        val sha256Hex: String,
        val paths: List<String>
    )

    data class AnalysisReport(
        val totalBytes: Long,
        val totalFiles: Int,
        val folders: List<FolderSizeSummary>,
        val largeFiles: List<FileEntryMeta>,
        val duplicateGroups: List<DuplicateGroup>,
        val emptyFolders: List<String>,
        val hashedCandidateCount: Int,
        val skippedUniqueCount: Int,
        val cancelled: Boolean
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "FerriteStorageAnalyzer").apply { isDaemon = true }
    }
    private val cancelFlag = AtomicBoolean(false)
    private val isClosed = AtomicBoolean(false)
    private var screenshotProtectionEnabled: Boolean = false
    private val trackedDialogs = mutableListOf<Dialog>()
    private val dialogRepainters = mutableMapOf<Dialog, (Boolean) -> Unit>()

    private fun isActivitySafe(): Boolean = !activity.isFinishing && !activity.isDestroyed

    private fun applyWindowSecurity(d: Dialog) {
        val win = d.window ?: return
        if (screenshotProtectionEnabled) {
            win.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            win.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    fun setScreenshotProtection(enabled: Boolean) {
        screenshotProtectionEnabled = enabled
        trackedDialogs.toList().forEach { applyWindowSecurity(it) }
    }

    fun isShowing(): Boolean = trackedDialogs.any { runCatching { it.isShowing }.getOrDefault(false) }

    fun dismiss() {
        cancelFlag.set(true)
        trackedDialogs.toList().forEach { d -> runCatching { if (d.isShowing) d.dismiss() } }
        trackedDialogs.clear()
        dialogRepainters.clear()
    }

    fun applyTheme(dark: Boolean) {
        if (!isActivitySafe()) return
        dialogRepainters.values.toList().forEach { painter ->
            runCatching { painter(dark) }
        }
    }

    fun open(rootDir: File, onFilesChanged: () -> Unit = {}) {
        if (!isActivitySafe()) return
        cancelFlag.set(false)
        isClosed.set(false)

        val dark = isDarkThemeProvider()
        val bgHex = if (dark) "#0E0E12" else "#FFFFFF"
        val cardHex = if (dark) "#16161D" else "#F1F5F9"
        val strokeHex = if (dark) "#1E1E26" else "#E2E8F0"
        val textPrimary = Color.parseColor(if (dark) "#F2F2F5" else "#0F172A")
        val textMuted = Color.parseColor(if (dark) "#9CA3AF" else "#475569")

        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(makeRoundedBg(bgHex, strokeHex, 16f))
        applyWindowSecurity(dialog)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(12))
            layoutParams = ViewGroup.LayoutParams(
                (activity.resources.displayMetrics.widthPixels * 0.94f).toInt(),
                (activity.resources.displayMetrics.heightPixels * 0.86f).toInt()
            )
        }

        val title = TextView(activity).apply {
            text = "Storage Space Analyzer"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(textPrimary)
        }
        val subtitle = TextView(activity).apply {
            text = rootDir.absolutePath
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setTextColor(textMuted)
            setPadding(0, dp(2), 0, dp(8))
        }
        root.addView(title)
        root.addView(subtitle)

        val progressWrap = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = makeRoundedBg(cardHex, strokeHex, 10f)
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
        }
        val progressTv = TextView(activity).apply {
            text = "Scanning…"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setTextColor(textPrimary)
            setPadding(0, dp(4), 0, 0)
        }
        progressWrap.addView(progressBar, matchWrap())
        progressWrap.addView(progressTv, matchWrap())
        root.addView(progressWrap, matchWrap(bottom = dp(8)))

        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(body)
        root.addView(scroll)

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnCancel = makeButton("Cancel Scan", dark, danger = true) {
            cancelFlag.set(true)
            progressTv.text = "Canceling…"
        }
        val btnCacheCleaner = makeButton("Cache Cleaner", dark, primary = true) {
            runCatching { dialog.dismiss() }
            onOpenCacheCleaner()
        }
        val btnClose = makeButton("Close", dark) {
            runCatching { dialog.dismiss() }
        }
        btnRow.addView(btnCancel, weighted(1f, dp(6)))
        btnRow.addView(btnCacheCleaner, weighted(1.1f, dp(6)))
        btnRow.addView(btnClose, weighted(0.8f, 0))
        root.addView(btnRow, matchWrap(top = dp(8)))

        dialog.setContentView(root)
        var lastReport: AnalysisReport? = null
        dialogRepainters[dialog] = { d ->
            val rBg = if (d) "#0E0E12" else "#FFFFFF"
            val rCard = if (d) "#16161D" else "#F1F5F9"
            val rStroke = if (d) "#1E1E26" else "#E2E8F0"
            val rPri = Color.parseColor(if (d) "#F2F2F5" else "#0F172A")
            val rMut = Color.parseColor(if (d) "#9CA3AF" else "#475569")
            dialog.window?.setBackgroundDrawable(makeRoundedBg(rBg, rStroke, 16f))
            title.setTextColor(rPri)
            subtitle.setTextColor(rMut)
            progressWrap.background = makeRoundedBg(rCard, rStroke, 10f)
            progressTv.setTextColor(rPri)
            btnClose.background = makeRoundedBg(rCard, if (d) "#262D40" else "#CBD5E1", 10f)
            btnClose.setTextColor(rPri)
            lastReport?.let { rep ->
                renderReport(body, rep, d, onFilesChanged) { runCatching { dialog.dismiss() } }
            }
        }
        trackedDialogs.add(dialog)
        dialog.setOnDismissListener {
            isClosed.set(true)
            cancelFlag.set(true)
            trackedDialogs.remove(dialog)
            dialogRepainters.remove(dialog)
            unregisterDialog(dialog)
            runCatching { ioExecutor.shutdownNow() }
        }

        registerDialog(dialog)
        applyWindowSecurity(dialog)
        dialog.show()

        ioExecutor.execute {
            var lastTick = 0L
            val report = scanDirectory(rootDir, cancelFlag) { msg ->
                val now = System.currentTimeMillis()
                if (now - lastTick >= PROGRESS_THROTTLE_MS) {
                    lastTick = now
                    mainHandler.post {
                        if (!isClosed.get() && dialog.isShowing) progressTv.text = msg
                    }
                }
            }
            mainHandler.post {
                if (isClosed.get() || !dialog.isShowing) return@post
                lastReport = report
                progressWrap.visibility = View.GONE
                btnCancel.visibility = View.GONE
                renderReport(body, report, isDarkThemeProvider(), onFilesChanged) {
                    runCatching { dialog.dismiss() }
                }
            }
        }
    }

    private fun renderReport(
        body: LinearLayout,
        report: AnalysisReport,
        dark: Boolean,
        onFilesChanged: () -> Unit,
        dismissParent: () -> Unit
    ) {
        body.removeAllViews()
        val cardHex = if (dark) "#13131A" else "#F8FAFC"
        val strokeHex = if (dark) "#242430" else "#CBD5E1"
        val textPrimary = Color.parseColor(if (dark) "#F2F2F5" else "#0F172A")
        val textMuted = Color.parseColor(if (dark) "#8A8A98" else "#475569")

        val summaryCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = makeRoundedBg(cardHex, strokeHex, 12f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val stateTag = if (report.cancelled) " (Canceled early)" else ""
        summaryCard.addView(TextView(activity).apply {
            text = "Scanned ${formatBytes(report.totalBytes)} across ${report.totalFiles} file(s)$stateTag"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTypeface(null, Typeface.BOLD)
            fontFeatureSettings = "tnum"
            setTextColor(textPrimary)
        })
        summaryCard.addView(TextView(activity).apply {
            text = "SHA-256 hashed ${report.hashedCandidateCount} size-collision file(s) • skipped ${report.skippedUniqueCount} unique-sized file(s)"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setTextColor(textMuted)
            setPadding(0, dp(3), 0, 0)
        })
        body.addView(summaryCard, matchWrap(bottom = dp(10)))

        // Folder Breakdown
        body.addView(sectionHeading("Folder Breakdown (Top 10)", textPrimary))
        if (report.folders.isEmpty()) {
            body.addView(mutedLine("No folders found.", textMuted))
        } else {
            report.folders.take(10).forEach { folder ->
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = makeRoundedBg(cardHex, strokeHex, 10f)
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                }
                row.addView(TextView(activity).apply {
                    text = folder.name
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(textPrimary)
                })
                row.addView(TextView(activity).apply {
                    text = "${formatBytes(folder.totalBytes)} • ${folder.fileCount} file(s)"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    typeface = Typeface.MONOSPACE
                    fontFeatureSettings = "tnum"
                    setTextColor(textMuted)
                })
                body.addView(row, matchWrap(bottom = dp(6)))
            }
        }

        // Large Files (> 100 MB)
        body.addView(sectionHeading("Large Files (> 100 MB): ${report.largeFiles.size}", textPrimary, top = dp(10)))
        if (report.largeFiles.isEmpty()) {
            body.addView(mutedLine("No files larger than 100 MB.", textMuted))
        } else {
            report.largeFiles.take(15).forEach { f ->
                body.addView(mutedLine("${formatBytes(f.sizeBytes)} • ${f.path}", textPrimary, mono = true))
            }
        }

        // Duplicate Groups (Size-first SHA-256)
        body.addView(sectionHeading("Duplicate Files: ${report.duplicateGroups.size} group(s)", textPrimary, top = dp(10)))
        if (report.duplicateGroups.isEmpty()) {
            body.addView(mutedLine("No exact duplicate files found.", textMuted))
        } else {
            report.duplicateGroups.take(12).forEach { g ->
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = makeRoundedBg(cardHex, strokeHex, 10f)
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                }
                card.addView(TextView(activity).apply {
                    text = "${g.paths.size} copies • ${formatBytes(g.sizeBytes)} each • sha256:${g.sha256Hex.take(10)}…"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    typeface = Typeface.MONOSPACE
                    fontFeatureSettings = "tnum"
                    setTextColor(textPrimary)
                })
                g.paths.take(4).forEach { p ->
                    card.addView(mutedLine(p, textMuted, mono = true))
                }
                body.addView(card, matchWrap(bottom = dp(6)))
            }
        }

        // Empty Folders cleanup
        body.addView(sectionHeading("Empty Folders: ${report.emptyFolders.size}", textPrimary, top = dp(10)))
        if (report.emptyFolders.isEmpty()) {
            body.addView(mutedLine("No deletable empty folders found.", textMuted))
        } else {
            val btnCleanEmpty = makeButton("Delete ${report.emptyFolders.size} Empty Folder(s)", dark, danger = true) {
                showThemedConfirmDialog(
                    title = "Delete ${report.emptyFolders.size} empty folder(s)?",
                    message = "Protected system and storage roots are always skipped.",
                    positiveLabel = "Delete",
                    isDestructive = true
                ) {
                    var deleted = 0
                    val deletedPaths = mutableListOf<String>()
                    report.emptyFolders.forEach { p ->
                        if (!LocalAdbEngine.isProtectedCriticalRoot(p)) {
                            val f = File(p)
                            if (f.exists() && f.isDirectory && f.listFiles()?.isEmpty() == true && f.delete()) {
                                deleted++
                                deletedPaths.add(p)
                            }
                        }
                    }
                    if (deletedPaths.isNotEmpty()) {
                        runCatching { MediaScannerConnection.scanFile(activity, deletedPaths.toTypedArray(), null, null) }
                    }
                    Toast.makeText(activity, "Removed $deleted empty folder(s)", Toast.LENGTH_SHORT).show()
                    onFilesChanged()
                    dismissParent()
                }
            }
            body.addView(btnCleanEmpty, matchWrap(bottom = dp(6)))
            report.emptyFolders.take(12).forEach { p ->
                body.addView(mutedLine(p, textMuted, mono = true))
            }
        }
    }

    private fun scanDirectory(
        rootDir: File,
        cancel: AtomicBoolean,
        onProgress: (String) -> Unit
    ): AnalysisReport {
        val stack = ArrayDeque<File>()
        stack.addLast(rootDir)
        val files = mutableListOf<FileEntryMeta>()
        val allDirs = LinkedHashSet<String>()
        val nonEmptyDirs = HashSet<String>()
        val topFolderMap = HashMap<String, Pair<Long, Int>>()
        var totalBytes = 0L

        val rootNorm = LocalAdbEngine.normalizeStoragePath(rootDir.absolutePath) ?: rootDir.absolutePath
        while (stack.isNotEmpty() && !cancel.get()) {
            val dir = stack.removeLast()
            val dirNorm = LocalAdbEngine.normalizeStoragePath(dir.absolutePath) ?: continue
            // Never walk into Android/data or Android/obb over FUSE (handled by UID 2000 ADB).
            if (dirNorm != rootNorm && LocalAdbEngine.shouldHandoffToAdb(dirNorm)) continue
            val children = dir.listFiles() ?: continue
            if (dirNorm != rootNorm) allDirs.add(dirNorm)
            if (children.isNotEmpty() && dirNorm != rootNorm) nonEmptyDirs.add(dirNorm)

            for (child in children) {
                if (cancel.get()) break
                val childNorm = LocalAdbEngine.normalizeStoragePath(child.absolutePath) ?: continue
                if (child.isDirectory) {
                    if (!LocalAdbEngine.shouldHandoffToAdb(childNorm)) {
                        stack.addLast(child)
                        nonEmptyDirs.add(dirNorm)
                    }
                } else if (child.isFile) {
                    val sz = child.length().coerceAtLeast(0L)
                    totalBytes += sz
                    files.add(FileEntryMeta(childNorm, child.name, sz, child.lastModified()))
                    val rel = childNorm.removePrefix(rootNorm).trimStart('/')
                    val topName = if (rel.contains('/')) rel.substringBefore('/') else "(root files)"
                    val prev = topFolderMap[topName] ?: (0L to 0)
                    topFolderMap[topName] = (prev.first + sz) to (prev.second + 1)
                    onProgress("Indexed ${files.size} file(s) • ${formatBytes(totalBytes)}")
                }
            }
        }

        val folders = topFolderMap.entries.map { (name, pair) ->
            FolderSizeSummary(
                path = if (name == "(root files)") rootNorm else "$rootNorm/$name",
                name = name,
                totalBytes = pair.first,
                fileCount = pair.second
            )
        }.sortedByDescending { it.totalBytes }

        val largeFiles = files.filter { it.sizeBytes >= LARGE_FILE_THRESHOLD_BYTES }.sortedByDescending { it.sizeBytes }

        val (duplicates, hashedCount) = if (!cancel.get()) {
            findSizeFirstDuplicates(files, cancel) { entry ->
                onProgress("Hashing duplicate candidate: ${entry.name}")
                runCatching { File(entry.path).inputStream().use { computeDigestHex(it, "SHA-256") } }.getOrNull()
            }
        } else {
            emptyList<DuplicateGroup>() to 0
        }

        val skippedUnique = (files.size - hashedCount).coerceAtLeast(0)
        val emptyFolders = findEmptyFolders(allDirs, nonEmptyDirs, LocalAdbEngine.PROTECTED_CRITICAL_ROOTS)

        return AnalysisReport(
            totalBytes = totalBytes,
            totalFiles = files.size,
            folders = folders,
            largeFiles = largeFiles,
            duplicateGroups = duplicates,
            emptyFolders = emptyFolders,
            hashedCandidateCount = hashedCount,
            skippedUniqueCount = skippedUnique,
            cancelled = cancel.get()
        )
    }

    private fun sectionHeading(textStr: String, color: Int, top: Int = dp(4)) = TextView(activity).apply {
        text = textStr
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTypeface(null, Typeface.BOLD)
        setTextColor(color)
        setPadding(0, top, 0, dp(4))
    }

    private fun mutedLine(textStr: String, color: Int, mono: Boolean = false) = TextView(activity).apply {
        text = textStr
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        if (mono) {
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
        }
        setTextColor(color)
        setPadding(0, dp(2), 0, dp(2))
    }

    private fun showThemedConfirmDialog(
        title: String,
        message: String,
        positiveLabel: String,
        isDestructive: Boolean = false,
        onConfirm: () -> Unit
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
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(null, Typeface.BOLD)
        }
        val msgTv = TextView(activity).apply {
            text = message
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(8), 0, dp(16))
        }
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnCancel = Button(activity).apply {
            isAllCaps = false
            text = "Cancel"
            minWidth = 0
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { runCatching { dlg.dismiss() } }
        }
        val btnOk = Button(activity).apply {
            isAllCaps = false
            text = positiveLabel
            minWidth = 0
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener {
                runCatching { dlg.dismiss() }
                onConfirm()
            }
        }
        row.addView(btnCancel, weighted(1f, dp(8)))
        row.addView(btnOk, weighted(1f, 0))
        card.addView(titleTv)
        card.addView(msgTv)
        card.addView(row, matchWrap())

        val repaint: (Boolean) -> Unit = { d ->
            card.background = makeRoundedBg(if (d) "#0E0E12" else "#FFFFFF", if (d) "#1E1E26" else "#E2E8F0", 16f)
            titleTv.setTextColor(Color.parseColor(if (d) "#F2F2F5" else "#0F172A"))
            msgTv.setTextColor(Color.parseColor(if (d) "#9CA3AF" else "#475569"))
            btnCancel.background = makeRoundedBg(if (d) "#16161D" else "#F1F5F9", if (d) "#1E1E26" else "#E2E8F0", 12f)
            btnCancel.setTextColor(Color.parseColor(if (d) "#F2F2F5" else "#0F172A"))
            btnOk.background = makeRoundedBg(
                if (isDestructive) "#EF4444" else "#2563EB",
                if (isDestructive) "#F87171" else "#3B82F6",
                12f
            )
            btnOk.setTextColor(Color.WHITE)
        }
        repaint(isDarkThemeProvider())

        dlg.setContentView(card)
        dlg.window?.setLayout(
            (activity.resources.displayMetrics.widthPixels * 0.90f).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        dialogRepainters[dlg] = repaint
        trackedDialogs.add(dlg)
        registerDialog(dlg)
        applyWindowSecurity(dlg)
        dlg.setOnDismissListener {
            trackedDialogs.remove(dlg)
            dialogRepainters.remove(dlg)
            unregisterDialog(dlg)
        }
        dlg.show()
    }

    private fun makeButton(label: String, dark: Boolean, primary: Boolean = false, danger: Boolean = false, onClick: () -> Unit) =
        Button(activity).apply {
            isAllCaps = false
            text = label
            minWidth = 0
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            background = when {
                danger -> makeRoundedBg("#EF4444", "#F87171", 10f)
                primary -> makeRoundedBg("#2563EB", "#3B82F6", 10f)
                else -> makeRoundedBg(if (dark) "#16161D" else "#F1F5F9", if (dark) "#1E1E26" else "#E2E8F0", 10f)
            }
            setTextColor(if (primary || danger) Color.WHITE else Color.parseColor(if (dark) "#F2F2F5" else "#0F172A"))
            setOnClickListener { onClick() }
        }

    private fun weighted(w: Float, endMargin: Int) =
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, w).apply { marginEnd = endMargin }

    private fun matchWrap(top: Int = 0, bottom: Int = 0) =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = top
            bottomMargin = bottom
        }

    private fun makeRoundedBg(fillHex: String, strokeHex: String, radiusDp: Float) =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * activity.resources.displayMetrics.density
            setColor(Color.parseColor(fillHex))
            setStroke(dp(1), Color.parseColor(strokeHex))
        }

    private fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).toInt().coerceAtLeast(1)

    private fun formatBytes(bytes: Long): String {
        val b = bytes.coerceAtLeast(0L)
        return when {
            b >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f GB", b / (1024.0 * 1024.0 * 1024.0))
            b >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", b / (1024.0 * 1024.0))
            b >= 1024L -> String.format(Locale.US, "%.1f KB", b / 1024.0)
            else -> "$b B"
        }
    }

    companion object {
        const val LARGE_FILE_THRESHOLD_BYTES = 100L * 1024L * 1024L // 100 MB
        const val PROGRESS_THROTTLE_MS = 120L

        /**
         * Pure-JVM size-first duplicate detector.
         * Groups files by exact byte size FIRST and calls [sha256Provider] ONLY for buckets
         * containing 2 or more files (never hashing unique-sized files).
         * Returns (duplicateGroupsSortedByWastedBytesDesc, totalFilesHashed).
         */
        fun findSizeFirstDuplicates(
            files: List<FileEntryMeta>,
            cancelFlag: AtomicBoolean = AtomicBoolean(false),
            sha256Provider: (FileEntryMeta) -> String?
        ): Pair<List<DuplicateGroup>, Int> {
            val bySize = HashMap<Long, MutableList<FileEntryMeta>>()
            for (f in files) {
                if (f.sizeBytes <= 0L) continue
                bySize.getOrPut(f.sizeBytes) { mutableListOf() }.add(f)
            }
            var hashedCount = 0
            val groups = mutableListOf<DuplicateGroup>()
            for ((size, bucket) in bySize) {
                if (cancelFlag.get()) break
                if (bucket.size < 2) continue // NEVER hash unique-sized files!
                val byHash = HashMap<String, MutableList<String>>()
                for (entry in bucket) {
                    if (cancelFlag.get()) break
                    hashedCount++
                    val digest = sha256Provider(entry)?.lowercase(Locale.ROOT) ?: continue
                    byHash.getOrPut(digest) { mutableListOf() }.add(entry.path)
                }
                for ((hash, paths) in byHash) {
                    if (paths.size >= 2) {
                        groups.add(DuplicateGroup(sizeBytes = size, sha256Hex = hash, paths = paths.sorted()))
                    }
                }
            }
            val sorted = groups.sortedByDescending { it.sizeBytes * (it.paths.size - 1) }
            return sorted to hashedCount
        }

        /**
         * Identifies empty directories while strictly excluding all critical protected roots.
         */
        fun findEmptyFolders(
            allDirPaths: Set<String>,
            nonEmptyDirPaths: Set<String>,
            protectedRoots: Set<String> = LocalAdbEngine.PROTECTED_CRITICAL_ROOTS
        ): List<String> {
            return allDirPaths.filter { raw ->
                val norm = LocalAdbEngine.normalizeStoragePath(raw) ?: return@filter false
                !nonEmptyDirPaths.contains(raw) &&
                    !nonEmptyDirPaths.contains(norm) &&
                    !protectedRoots.contains(norm)
            }.sorted()
        }

        fun computeDigestHex(input: InputStream, algorithm: String): String {
            val md = MessageDigest.getInstance(algorithm)
            val buf = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                md.update(buf, 0, read)
            }
            return md.digest().joinToString("") { String.format(Locale.US, "%02x", it) }
        }

        fun computeBytesDigestHex(bytes: ByteArray, algorithm: String): String {
            val md = MessageDigest.getInstance(algorithm)
            md.update(bytes)
            return md.digest().joinToString("") { String.format(Locale.US, "%02x", it) }
        }
    }
}
