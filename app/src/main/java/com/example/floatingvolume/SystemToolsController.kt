package com.example.floatingvolume

import android.app.Activity
import android.app.Dialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.BufferedInputStream
import java.io.InputStream
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipInputStream

/**
 * Explicit BroadcastReceiver for PackageInstaller commit status callbacks.
 * Declared in AndroidManifest.xml with android:exported="false" so API 34-36
 * accepts PendingIntent.FLAG_MUTABLE without throwing IllegalArgumentException.
 */
class PackageInstallStatusReceiver : BroadcastReceiver() {

    interface StatusListener {
        fun onPackageInstallStatus(sessionId: Int, status: Int, message: String)
    }

    override fun onReceive(context: Context, intent: Intent) {
        val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        val status = intent.getIntExtra(
            PackageInstaller.EXTRA_STATUS,
            PackageInstaller.STATUS_FAILURE
        )
        val rawMessage = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()

        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirmIntent: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_INTENT)
            }
            if (confirmIntent != null) {
                confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try {
                    context.startActivity(confirmIntent)
                    dispatch(sessionId, status, "System installer prompt opened. Confirm to finish.")
                } catch (t: Throwable) {
                    val reason = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                    dispatch(
                        sessionId,
                        PackageInstaller.STATUS_FAILURE,
                        "Unable to open installer prompt: $reason"
                    )
                }
            } else {
                dispatch(
                    sessionId,
                    PackageInstaller.STATUS_FAILURE,
                    "Missing confirmation intent from system installer."
                )
            }
            return
        }

        val message = rawMessage.ifBlank { statusLabel(status) }
        dispatch(sessionId, status, message)
    }

    companion object {
        @Volatile
        private var listenerRef: WeakReference<StatusListener>? = null

        fun setListener(listener: StatusListener?) {
            listenerRef = if (listener != null) WeakReference(listener) else null
        }

        private fun dispatch(sessionId: Int, status: Int, message: String) {
            val target = listenerRef?.get() ?: return
            Handler(Looper.getMainLooper()).post {
                target.onPackageInstallStatus(sessionId, status, message)
            }
        }

        fun statusLabel(status: Int): String = when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> "Waiting for user confirmation"
            PackageInstaller.STATUS_SUCCESS -> "Installed successfully"
            PackageInstaller.STATUS_FAILURE_ABORTED -> "Installation aborted by user or system"
            PackageInstaller.STATUS_FAILURE_BLOCKED -> "Installation blocked by device policy"
            PackageInstaller.STATUS_FAILURE_CONFLICT -> "Package conflicts with an existing app (signature mismatch)"
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "Package incompatible with this device or Android version"
            PackageInstaller.STATUS_FAILURE_INVALID -> "Invalid APK or incomplete split bundle"
            PackageInstaller.STATUS_FAILURE_STORAGE -> "Insufficient storage space to install"
            else -> "Installation failed (code $status)"
        }
    }
}

class SystemToolsController(
    private val activity: Activity,
    private val hostContainer: LinearLayout,
    private val isDarkThemeProvider: () -> Boolean,
    private val onPickPackageDocument: () -> Unit
) : PackageInstallStatusReceiver.StatusListener {

    private data class PackagePreview(
        val uri: Uri,
        val displayName: String,
        val fileSizeBytes: Long,
        val isBundle: Boolean,
        val apkEntryNames: List<String>,
        val apkEntryCount: Int,
        val declaredUncompressedBytes: Long,
        val hasUnknownEntrySizes: Boolean,
        val obbEntryCount: Int,
        val availableBytes: Long,
        val errorMessage: String? = null
    )

    internal class TailByteBuffer(private val maxBytes: Int) {
        private val buffer = ByteArray(maxBytes)
        private var writePos = 0
        private var filled = 0
        var totalBytesSeen: Long = 0L
            private set
        var wasTruncated: Boolean = false
            private set

        @Synchronized
        fun append(chunk: ByteArray, offset: Int, length: Int) {
            if (length <= 0) return
            totalBytesSeen += length
            if (length >= maxBytes) {
                System.arraycopy(chunk, offset + (length - maxBytes), buffer, 0, maxBytes)
                writePos = 0
                filled = maxBytes
                wasTruncated = true
                return
            }
            if (totalBytesSeen > maxBytes) {
                wasTruncated = true
            }
            val firstPart = minOf(length, maxBytes - writePos)
            System.arraycopy(chunk, offset, buffer, writePos, firstPart)
            val remaining = length - firstPart
            if (remaining > 0) {
                System.arraycopy(chunk, offset + firstPart, buffer, 0, remaining)
            }
            writePos = (writePos + length) % maxBytes
            filled = minOf(maxBytes, filled + length)
        }

        @Synchronized
        fun snapshotUtf8(): String {
            if (filled == 0) return ""
            val out = ByteArray(filled)
            val start = if (filled < maxBytes) 0 else writePos
            val firstPart = minOf(filled, maxBytes - start)
            System.arraycopy(buffer, start, out, 0, firstPart)
            val remaining = filled - firstPart
            if (remaining > 0) {
                System.arraycopy(buffer, 0, out, firstPart, remaining)
            }
            return String(out, Charsets.UTF_8)
        }

        @Synchronized
        fun clear() {
            writePos = 0
            filled = 0
            totalBytesSeen = 0L
            wasTruncated = false
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "FerriteSysToolsIo").apply { isDaemon = true }
    }
    private val shellExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "FerriteDiagShell").apply { isDaemon = true }
    }
    private val watchdogExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "FerriteShellWatchdog").apply { isDaemon = true }
    }
    private val activeDialogs = CopyOnWriteArrayList<Dialog>()

    private val isDetached = AtomicBoolean(false)
    private val isInspecting = AtomicBoolean(false)
    private val isInstalling = AtomicBoolean(false)
    private val installCancelRequested = AtomicBoolean(false)
    private val activeSessionId = AtomicInteger(-1)
    private val sessionCommitted = AtomicBoolean(false)

    private val isShellRunning = AtomicBoolean(false)
    private val shellStopRequested = AtomicBoolean(false)
    private val shellTimedOut = AtomicBoolean(false)
    @Volatile
    private var activeProcess: Process? = null
    @Volatile
    private var activeWatchdog: ScheduledFuture<*>? = null
    private val shellTailBuffer = TailByteBuffer(MAX_SHELL_OUTPUT_BYTES)

    private var currentPreview: PackagePreview? = null
    private var isDark: Boolean = true
    private var lastShellStatusText: String = "Idle • working dir: app files"
    private var lastShellOutputText: String = ""
    private var lastInstallStatusText: String = "Select an .apk or split bundle (.apks, .xapk, .apkm, .zip)"
    private var lastInstallTone: Int = TONE_MUTED

    // Root views kept for explicit theme parity updates
    private val themedCards = mutableListOf<View>()
    private val themedSubCards = mutableListOf<View>()
    private val themedPrimaryTexts = mutableListOf<TextView>()
    private val themedMutedTexts = mutableListOf<TextView>()
    private val themedSecondaryButtons = mutableListOf<Button>()
    private val themedPresetButtons = mutableListOf<Button>()
    private var uiBuilt = false

    // Installer UI references
    private lateinit var tvInstallPermBadge: TextView
    private lateinit var btnGrantInstallPerm: Button
    private lateinit var btnPickPackage: Button
    private lateinit var btnInstallPackage: Button
    private lateinit var btnCancelInstall: Button
    private lateinit var tvSelectedPkgName: TextView
    private lateinit var tvSelectedPkgMeta: TextView
    private lateinit var tvObbWarning: TextView
    private lateinit var progressInstall: ProgressBar
    private lateinit var tvInstallStatus: TextView

    // Shell UI references
    private lateinit var tvSandboxNotice: TextView
    private lateinit var presetScrollView: HorizontalScrollView
    private lateinit var etShellCommand: EditText
    private lateinit var btnRunShell: Button
    private lateinit var btnStopShell: Button
    private lateinit var btnCopyShellOutput: Button
    private lateinit var btnClearShellOutput: Button
    private lateinit var tvShellMeta: TextView
    private lateinit var scrollShellOutput: ScrollView
    private lateinit var tvShellOutput: TextView

    fun attach() {
        isDetached.set(false)
        PackageInstallStatusReceiver.setListener(this)
        isDark = isDarkThemeProvider()
        if (!uiBuilt) {
            buildUi()
            uiBuilt = true
        }
        applyTheme(isDark)
        refresh()
    }

    fun refresh() {
        if (!uiBuilt || isDetached.get()) return
        updateInstallPermissionUi()
        updateInstallActionStates()
        updateShellActionStates()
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
        val inputBg = if (dark) "#121217" else "#F8FAFC"
        val inputStroke = if (dark) "#262D40" else "#CBD5E1"
        val accentText = Color.parseColor(if (dark) "#00E5FF" else "#0284C7")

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
        themedPresetButtons.forEach { b ->
            b.background = makeRoundedBg(
                if (dark) "#121217" else "#F8FAFC",
                if (dark) "#262D40" else "#CBD5E1",
                10f
            )
            b.setTextColor(accentText)
        }

        btnPickPackage.background = makeRoundedBg("#2563EB", "#3B82F6", 10f)
        btnPickPackage.setTextColor(Color.WHITE)

        btnInstallPackage.background = makeRoundedBg(
            if (canStartInstall()) "#059669" else if (dark) "#1A2220" else "#E2E8F0",
            if (canStartInstall()) "#10B981" else if (dark) "#263330" else "#CBD5E1",
            10f
        )
        btnInstallPackage.setTextColor(
            if (canStartInstall()) Color.WHITE else textMuted
        )

        btnCancelInstall.background = makeRoundedBg(
            if (isInstalling.get()) "#991B1B" else if (dark) "#1E1618" else "#FEE2E2",
            if (isInstalling.get()) "#EF4444" else if (dark) "#3A2226" else "#FCA5A5",
            10f
        )
        btnCancelInstall.setTextColor(
            if (isInstalling.get()) Color.WHITE else Color.parseColor(if (dark) "#FCA5A5" else "#991B1B")
        )

        btnGrantInstallPerm.background = makeRoundedBg("#D97706", "#F59E0B", 10f)
        btnGrantInstallPerm.setTextColor(Color.WHITE)

        btnRunShell.background = makeRoundedBg("#2563EB", "#3B82F6", 10f)
        btnRunShell.setTextColor(Color.WHITE)

        btnStopShell.background = makeRoundedBg(
            if (isShellRunning.get()) "#991B1B" else if (dark) "#1E1618" else "#FEE2E2",
            if (isShellRunning.get()) "#EF4444" else if (dark) "#3A2226" else "#FCA5A5",
            10f
        )
        btnStopShell.setTextColor(
            if (isShellRunning.get()) Color.WHITE else Color.parseColor(if (dark) "#FCA5A5" else "#991B1B")
        )

        etShellCommand.background = makeRoundedBg(inputBg, inputStroke, 10f)
        etShellCommand.setTextColor(textPrimary)
        etShellCommand.setHintTextColor(textMuted)

        tvSandboxNotice.background = makeRoundedBg(
            if (dark) "#1A1625" else "#FEF3C7",
            if (dark) "#4C3B78" else "#F59E0B",
            10f
        )
        tvSandboxNotice.setTextColor(Color.parseColor(if (dark) "#DDD6FE" else "#92400E"))

        tvObbWarning.background = makeRoundedBg(
            if (dark) "#231B12" else "#FEF3C7",
            if (dark) "#785322" else "#F59E0B",
            10f
        )
        tvObbWarning.setTextColor(Color.parseColor(if (dark) "#FCD34D" else "#92400E"))

        tvShellOutput.setTextColor(Color.parseColor(if (dark) "#C7F9CC" else "#0F172A"))
        applyInstallStatusTone(lastInstallTone)
        updateInstallPermissionUi()
    }

    fun handlePackageDocumentUri(uri: Uri) {
        openInstallFromUri(uri, displayNameHint = null)
    }

    fun openInstallFromUri(uri: Uri, displayNameHint: String? = null) {
        if (isDetached.get()) return
        if (isInstalling.get()) {
            Toast.makeText(activity, "Finish or cancel the active installation first", Toast.LENGTH_SHORT).show()
            return
        }
        isInspecting.set(true)
        currentPreview = null
        tvSelectedPkgName.text = displayNameHint?.takeIf { it.isNotBlank() }?.let { "Scanning $it…" } ?: "Scanning package…"
        tvSelectedPkgMeta.text = "Reading archive headers safely off the main thread…"
        tvObbWarning.visibility = View.GONE
        setInstallStatus("Inspecting selected document…", TONE_INFO)
        updateInstallActionStates()

        ioExecutor.execute {
            val preview = inspectPackageUri(uri, displayNameHint)
            if (isDetached.get()) return@execute
            mainHandler.post {
                if (isDetached.get()) return@post
                isInspecting.set(false)
                currentPreview = preview
                renderPreview(preview)
                updateInstallActionStates()
                applyTheme(isDark)
            }
        }
    }

    override fun onPackageInstallStatus(sessionId: Int, status: Int, message: String) {
        if (isDetached.get()) return
        val tracked = activeSessionId.get()
        if (tracked != -1 && sessionId != -1 && sessionId != tracked) {
            return
        }
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                progressInstall.isIndeterminate = true
                progressInstall.visibility = View.VISIBLE
                setInstallStatus(message, TONE_INFO)
            }
            PackageInstaller.STATUS_SUCCESS -> {
                isInstalling.set(false)
                sessionCommitted.set(false)
                activeSessionId.set(-1)
                progressInstall.visibility = View.GONE
                setInstallStatus("Success: $message", TONE_OK)
                Toast.makeText(activity, "Package installed successfully", Toast.LENGTH_SHORT).show()
            }
            else -> {
                if (sessionId != -1) {
                    runCatching { activity.packageManager.packageInstaller.abandonSession(sessionId) }
                }
                isInstalling.set(false)
                sessionCommitted.set(false)
                activeSessionId.set(-1)
                progressInstall.visibility = View.GONE
                setInstallStatus(message, TONE_ERROR)
            }
        }
        updateInstallActionStates()
        applyTheme(isDark)
    }

    fun detach() {
        isDetached.set(true)
        PackageInstallStatusReceiver.setListener(null)
        stopShellCommand(userInitiated = false)

        // Abandon only uncommitted streaming sessions; do not kill an already-committed system dialog.
        val pendingSession = activeSessionId.get()
        if (pendingSession != -1 && !sessionCommitted.get()) {
            installCancelRequested.set(true)
            runCatching { activity.packageManager.packageInstaller.abandonSession(pendingSession) }
            activeSessionId.set(-1)
        }

        activeDialogs.forEach { d -> runCatching { if (d.isShowing) d.dismiss() } }
        activeDialogs.clear()
        runCatching { activeWatchdog?.cancel(true) }
        runCatching { ioExecutor.shutdownNow() }
        runCatching { shellExecutor.shutdownNow() }
        runCatching { watchdogExecutor.shutdownNow() }
    }

    private fun buildUi() {
        hostContainer.removeAllViews()
        themedCards.clear()
        themedSubCards.clear()
        themedPrimaryTexts.clear()
        themedMutedTexts.clear()
        themedSecondaryButtons.clear()
        themedPresetButtons.clear()

        // CARD 1: Native APK & Split-APK Installer
        val installerCard = createCard()
        hostContainer.addView(installerCard)

        val installerTitle = TextView(activity).apply {
            text = "Native APK & Split-APK Installer"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(null, Typeface.BOLD)
        }
        themedPrimaryTexts.add(installerTitle)
        installerCard.addView(installerTitle)

        val installerSub = TextView(activity).apply {
            text = "Uses Android PackageInstaller directly — zero Shizuku or extra libraries. Supports .apk and split bundles (.apks, .xapk, .apkm, .zip)."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(4), 0, dp(10))
        }
        themedMutedTexts.add(installerSub)
        installerCard.addView(installerSub)

        val permRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        themedSubCards.add(permRow)
        installerCard.addView(permRow, matchWrap(bottom = dp(10)))

        tvInstallPermBadge = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            fontFeatureSettings = "tnum"
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        permRow.addView(tvInstallPermBadge)

        btnGrantInstallPerm = Button(activity).apply {
            isAllCaps = false
            text = "Allow"
            minWidth = dp(76)
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { openUnknownAppsSettings() }
        }
        permRow.addView(btnGrantInstallPerm)

        val pkgInfoBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        themedSubCards.add(pkgInfoBox)
        installerCard.addView(pkgInfoBox, matchWrap(bottom = dp(10)))

        tvSelectedPkgName = TextView(activity).apply {
            text = "No package selected"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(null, Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.MIDDLE
        }
        themedPrimaryTexts.add(tvSelectedPkgName)
        pkgInfoBox.addView(tvSelectedPkgName)

        tvSelectedPkgMeta = TextView(activity).apply {
            text = "Free app storage: ${formatBytes(queryAvailableBytes())}"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(0, dp(4), 0, 0)
        }
        themedMutedTexts.add(tvSelectedPkgMeta)
        pkgInfoBox.addView(tvSelectedPkgMeta)

        tvObbWarning = TextView(activity).apply {
            visibility = View.GONE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        installerCard.addView(tvObbWarning, matchWrap(bottom = dp(10)))

        progressInstall = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
        }
        installerCard.addView(progressInstall, matchWrap(bottom = dp(8)))

        tvInstallStatus = TextView(activity).apply {
            text = lastInstallStatusText
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(0, 0, 0, dp(10))
        }
        installerCard.addView(tvInstallStatus)

        btnPickPackage = Button(activity).apply {
            isAllCaps = false
            text = "Pick APK / Bundle (.apk, .apks, .xapk, .apkm, .zip)"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { onPickPackageDocument() }
        }
        installerCard.addView(btnPickPackage, matchWrap(bottom = dp(8)))

        val installActionsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        btnInstallPackage = Button(activity).apply {
            isAllCaps = false
            text = "Install"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { startInstallSelectedPackage() }
        }
        btnCancelInstall = Button(activity).apply {
            isAllCaps = false
            text = "Cancel"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { cancelActiveInstall() }
        }
        installActionsRow.addView(
            btnInstallPackage,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        )
        installActionsRow.addView(
            btnCancelInstall,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        installerCard.addView(installActionsRow, matchWrap())

        // CARD 2: Local Diagnostics Shell
        val shellCard = createCard(topMargin = dp(12))
        hostContainer.addView(shellCard)

        val shellTitle = TextView(activity).apply {
            text = "Local Diagnostics Shell"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(null, Typeface.BOLD)
        }
        themedPrimaryTexts.add(shellTitle)
        shellCard.addView(shellTitle)

        val shellSub = TextView(activity).apply {
            text = "Unprivileged on-device sh runner with 20s timeout and 256 KB tail-safe output buffer."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(4), 0, dp(8))
        }
        themedMutedTexts.add(shellSub)
        shellCard.addView(shellSub)

        tvSandboxNotice = TextView(activity).apply {
            text = "Sandbox notice: Runs inside app files directory as an unprivileged app process. Privileged commands like pm, dumpsys, settings put, or reading other apps' /data/data are restricted by Android."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        shellCard.addView(tvSandboxNotice, matchWrap(bottom = dp(10)))

        val presetLabel = TextView(activity).apply {
            text = "Quick presets"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, dp(4))
        }
        themedMutedTexts.add(presetLabel)
        shellCard.addView(presetLabel)

        presetScrollView = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            tag = "storage_interactive_horizontal"
        }
        val presetRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val presets = listOf(
            "Android Ver" to "getprop ro.build.version.release",
            "Disk (df -h)" to "df -h",
            "Uptime" to "uptime",
            "Kernel" to "uname -a",
            "Memory" to "cat /proc/meminfo",
            "CPU Info" to "cat /proc/cpuinfo",
            "Files (ls)" to "ls -la"
        )
        presets.forEachIndexed { idx, (label, command) ->
            val chip = Button(activity).apply {
                isAllCaps = false
                text = label
                minWidth = 0
                minHeight = dp(48)
                setPadding(dp(12), dp(6), dp(12), dp(6))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                setOnClickListener {
                    etShellCommand.setText(command)
                    etShellCommand.setSelection(command.length)
                    runShellCommand(command)
                }
            }
            themedPresetButtons.add(chip)
            presetRow.addView(
                chip,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (idx < presets.lastIndex) marginEnd = dp(6)
                }
            )
        }
        presetScrollView.addView(presetRow)
        shellCard.addView(presetScrollView, matchWrap(bottom = dp(10)))

        etShellCommand = EditText(activity).apply {
            hint = "Enter shell command (e.g. df -h)"
            setText("getprop ro.build.version.release")
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.MONOSPACE
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_GO
            minHeight = dp(48)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                    runShellCommand(text.toString())
                    true
                } else false
            }
        }
        shellCard.addView(etShellCommand, matchWrap(bottom = dp(8)))

        val runRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        btnRunShell = Button(activity).apply {
            isAllCaps = false
            text = "Run"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { runShellCommand(etShellCommand.text.toString()) }
        }
        btnStopShell = Button(activity).apply {
            isAllCaps = false
            text = "Stop"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { stopShellCommand(userInitiated = true) }
        }
        btnCopyShellOutput = Button(activity).apply {
            isAllCaps = false
            text = "Copy"
            minWidth = dp(64)
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { copyShellOutput() }
        }
        btnClearShellOutput = Button(activity).apply {
            isAllCaps = false
            text = "Clear"
            minWidth = dp(64)
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { clearShellOutput() }
        }
        themedSecondaryButtons.add(btnCopyShellOutput)
        themedSecondaryButtons.add(btnClearShellOutput)

        runRow.addView(
            btnRunShell,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.1f).apply { marginEnd = dp(6) }
        )
        runRow.addView(
            btnStopShell,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) }
        )
        runRow.addView(
            btnCopyShellOutput,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) }
        )
        runRow.addView(
            btnClearShellOutput,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        shellCard.addView(runRow, matchWrap(bottom = dp(8)))

        tvShellMeta = TextView(activity).apply {
            text = lastShellStatusText
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(0, 0, 0, dp(6))
        }
        themedMutedTexts.add(tvShellMeta)
        shellCard.addView(tvShellMeta)

        val outputBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        themedSubCards.add(outputBox)
        scrollShellOutput = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(220)
            )
        }
        tvShellOutput = TextView(activity).apply {
            text = "Output appears here."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setTextIsSelectable(true)
        }
        scrollShellOutput.addView(tvShellOutput)
        outputBox.addView(scrollShellOutput)
        shellCard.addView(outputBox, matchWrap())
    }

    private fun inspectPackageUri(uri: Uri, displayNameHint: String? = null): PackagePreview {
        var displayName = displayNameHint?.takeIf { it.isNotBlank() } ?: "package.apk"
        var fileSizeBytes = -1L
        runCatching {
            activity.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) {
                        val n = cursor.getString(nameIdx)
                        if (!n.isNullOrBlank()) displayName = n
                    }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        fileSizeBytes = cursor.getLong(sizeIdx)
                    }
                }
            }
        }
        val availableBytes = queryAvailableBytes()
        val lower = displayName.lowercase(Locale.ROOT)
        val isBundle = lower.endsWith(".apks") ||
            lower.endsWith(".xapk") ||
            lower.endsWith(".apkm") ||
            lower.endsWith(".zip")
        val isApk = lower.endsWith(".apk")

        if (!isApk && !isBundle) {
            return PackagePreview(
                uri = uri,
                displayName = displayName,
                fileSizeBytes = fileSizeBytes,
                isBundle = false,
                apkEntryNames = emptyList(),
                apkEntryCount = 0,
                declaredUncompressedBytes = 0L,
                hasUnknownEntrySizes = false,
                obbEntryCount = 0,
                availableBytes = availableBytes,
                errorMessage = "Unsupported file type. Select .apk, .apks, .xapk, .apkm, or .zip."
            )
        }

        if (isApk) {
            val validZip = runCatching {
                activity.contentResolver.openInputStream(uri)?.use { hasZipMagicHeader(it) } ?: false
            }.getOrDefault(false)
            if (!validZip) {
                return PackagePreview(
                    uri = uri,
                    displayName = displayName,
                    fileSizeBytes = fileSizeBytes,
                    isBundle = false,
                    apkEntryNames = emptyList(),
                    apkEntryCount = 0,
                    declaredUncompressedBytes = 0L,
                    hasUnknownEntrySizes = false,
                    obbEntryCount = 0,
                    availableBytes = availableBytes,
                    errorMessage = "File does not have a valid APK/ZIP header."
                )
            }
            return PackagePreview(
                uri = uri,
                displayName = displayName,
                fileSizeBytes = fileSizeBytes,
                isBundle = false,
                apkEntryNames = listOf(displayName),
                apkEntryCount = 1,
                declaredUncompressedBytes = maxOf(0L, fileSizeBytes),
                hasUnknownEntrySizes = fileSizeBytes < 0L,
                obbEntryCount = 0,
                availableBytes = availableBytes
            )
        }

        val apkNames = mutableListOf<String>()
        var obbCount = 0
        var totalDeclared = 0L
        var unknownSize = false
        var scanError: String? = null

        try {
            val raw = activity.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("Could not open selected archive.")
            ZipInputStream(BufferedInputStream(raw, IO_BUFFER_BYTES)).use { zis ->
                var entry = zis.nextEntry
                var guard = 0
                while (entry != null && guard < MAX_INSPECT_ENTRIES) {
                    guard++
                    if (!entry.isDirectory) {
                        val entryLower = entry.name.lowercase(Locale.ROOT)
                        when {
                            entryLower.endsWith(".apk") -> {
                                apkNames.add(entry.name.substringAfterLast('/'))
                                if (entry.size >= 0L) {
                                    totalDeclared += entry.size
                                } else {
                                    unknownSize = true
                                }
                            }
                            entryLower.endsWith(".obb") -> {
                                obbCount++
                            }
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
        } catch (t: Throwable) {
            scanError = "Could not inspect archive: ${t.message ?: t.javaClass.simpleName}"
        }

        if (scanError == null && apkNames.isEmpty()) {
            scanError = "Archive contains zero .apk entries. Cannot install."
        }

        return PackagePreview(
            uri = uri,
            displayName = displayName,
            fileSizeBytes = fileSizeBytes,
            isBundle = true,
            apkEntryNames = apkNames.take(6),
            apkEntryCount = apkNames.size,
            declaredUncompressedBytes = totalDeclared,
            hasUnknownEntrySizes = unknownSize,
            obbEntryCount = obbCount,
            availableBytes = availableBytes,
            errorMessage = scanError
        )
    }

    private fun renderPreview(preview: PackagePreview) {
        tvSelectedPkgName.text = preview.displayName
        val sizeStr = if (preview.fileSizeBytes >= 0L) formatBytes(preview.fileSizeBytes) else "unknown"
        val freeStr = formatBytes(preview.availableBytes)
        val kindStr = if (preview.isBundle) {
            "Split bundle • ${preview.apkEntryCount} APK(s)"
        } else {
            "Single APK"
        }
        val extraSize = if (preview.isBundle && preview.declaredUncompressedBytes > 0L) {
            " • est. ${formatBytes(preview.declaredUncompressedBytes)}" + (if (preview.hasUnknownEntrySizes) "+" else "")
        } else ""
        val splitsLine = if (preview.apkEntryNames.isNotEmpty() && preview.isBundle) {
            val suffix = if (preview.apkEntryCount > preview.apkEntryNames.size) {
                " +${preview.apkEntryCount - preview.apkEntryNames.size} more"
            } else ""
            "\nSplits: ${preview.apkEntryNames.joinToString(", ")}$suffix"
        } else ""
        tvSelectedPkgMeta.text = "$kindStr • $sizeStr$extraSize\nFree space: $freeStr$splitsLine"

        if (preview.obbEntryCount > 0) {
            tvObbWarning.visibility = View.VISIBLE
            tvObbWarning.text = "Scoped storage notice: This bundle contains ${preview.obbEntryCount} .obb expansion file(s). Android blocks writing to Android/obb without elevated access — only the APK split(s) will be installed."
        } else {
            tvObbWarning.visibility = View.GONE
        }

        if (preview.errorMessage != null) {
            setInstallStatus(preview.errorMessage, TONE_ERROR)
        } else if (preview.fileSizeBytes > 0L && preview.availableBytes > 0L && preview.fileSizeBytes * 2 > preview.availableBytes) {
            setInstallStatus("Warning: low free storage (${freeStr}) for this package. Tap Install to try.", TONE_INFO)
        } else {
            setInstallStatus("Ready to install ${preview.apkEntryCount} APK file(s).", TONE_OK)
        }
    }

    private fun startInstallSelectedPackage() {
        val preview = currentPreview ?: return
        if (preview.errorMessage != null || preview.apkEntryCount <= 0) {
            setInstallStatus(preview.errorMessage ?: "Select a valid APK or split bundle first.", TONE_ERROR)
            return
        }
        if (!canRequestPackageInstallsSafe()) {
            setInstallStatus("Enable 'Install unknown apps' first, then tap Install.", TONE_ERROR)
            openUnknownAppsSettings()
            return
        }
        if (!isInstalling.compareAndSet(false, true)) return
        installCancelRequested.set(false)
        sessionCommitted.set(false)

        progressInstall.isIndeterminate = preview.fileSizeBytes <= 0L
        progressInstall.progress = 0
        progressInstall.visibility = View.VISIBLE
        setInstallStatus("Creating PackageInstaller session…", TONE_INFO)
        updateInstallActionStates()
        applyTheme(isDark)

        ioExecutor.execute {
            streamPackageIntoInstaller(preview)
        }
    }

    private fun streamPackageIntoInstaller(preview: PackagePreview) {
        val packageInstaller = activity.packageManager.packageInstaller
        var sessionId = -1
        var session: PackageInstaller.Session? = null
        try {
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
            }
            sessionId = packageInstaller.createSession(params)
            activeSessionId.set(sessionId)
            session = packageInstaller.openSession(sessionId)

            val usedNames = HashSet<String>()
            val buffer = ByteArray(IO_BUFFER_BYTES)
            var bytesWrittenTotal = 0L
            var lastUiUpdateMs = 0L
            var apkCount = 0
            var obbCount = 0

            val openStream = activity.contentResolver.openInputStream(preview.uri)
                ?: throw IllegalStateException("Could not open selected document URI.")

            openStream.use { raw ->
                if (!preview.isBundle) {
                    val splitName = sanitizeApkEntryName(preview.displayName, usedNames)
                    // Always pass -1L sizeBytes to openWrite for reliable streaming across SAF providers.
                    session.openWrite(splitName, 0L, -1L).use { out ->
                        while (true) {
                            if (installCancelRequested.get() || isDetached.get()) {
                                throw InterruptedException("Install canceled")
                            }
                            val read = raw.read(buffer)
                            if (read <= 0) break
                            out.write(buffer, 0, read)
                            bytesWrittenTotal += read
                            val now = System.currentTimeMillis()
                            if (now - lastUiUpdateMs >= 120L) {
                                lastUiUpdateMs = now
                                postInstallProgress(bytesWrittenTotal, preview.fileSizeBytes, 1, 1)
                            }
                        }
                        session.fsync(out)
                    }
                    apkCount = 1
                } else {
                    ZipInputStream(BufferedInputStream(raw, IO_BUFFER_BYTES)).use { zis ->
                        var entry = zis.nextEntry
                        while (entry != null) {
                            if (installCancelRequested.get() || isDetached.get()) {
                                throw InterruptedException("Install canceled")
                            }
                            if (!entry.isDirectory) {
                                val entryLower = entry.name.lowercase(Locale.ROOT)
                                if (entryLower.endsWith(".obb")) {
                                    obbCount++
                                } else if (entryLower.endsWith(".apk")) {
                                    val splitName = sanitizeApkEntryName(entry.name, usedNames)
                                    // Always pass -1L sizeBytes because ZipEntry.size is frequently -1.
                                    session.openWrite(splitName, 0L, -1L).use { out ->
                                        while (true) {
                                            if (installCancelRequested.get() || isDetached.get()) {
                                                throw InterruptedException("Install canceled")
                                            }
                                            val read = zis.read(buffer)
                                            if (read <= 0) break
                                            out.write(buffer, 0, read)
                                            bytesWrittenTotal += read
                                            val now = System.currentTimeMillis()
                                            if (now - lastUiUpdateMs >= 120L) {
                                                lastUiUpdateMs = now
                                                postInstallProgress(
                                                    bytesWrittenTotal,
                                                    maxOf(preview.declaredUncompressedBytes, preview.fileSizeBytes),
                                                    apkCount + 1,
                                                    preview.apkEntryCount
                                                )
                                            }
                                        }
                                        session.fsync(out)
                                    }
                                    apkCount++
                                }
                            }
                            zis.closeEntry()
                            entry = zis.nextEntry
                        }
                    }
                }
            }

            if (apkCount == 0) {
                throw IllegalStateException("Archive contains zero .apk entries. Session abandoned.")
            }
            if (installCancelRequested.get() || isDetached.get()) {
                throw InterruptedException("Install canceled")
            }

            // Explicit target receiver + FLAG_MUTABLE satisfies Android 14-16 (API 34-36) requirements.
            val callbackIntent = Intent(activity.applicationContext, PackageInstallStatusReceiver::class.java)
            val pendingFlags = PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            val pendingIntent = PendingIntent.getBroadcast(
                activity.applicationContext,
                sessionId,
                callbackIntent,
                pendingFlags
            )

            sessionCommitted.set(true)
            session.commit(pendingIntent.intentSender)
            runCatching { session.close() }
            session = null

            val obbNote = if (obbCount > 0) " (${obbCount} .obb skipped due to scoped storage)" else ""
            mainHandler.post {
                if (isDetached.get()) return@post
                progressInstall.isIndeterminate = true
                setInstallStatus("Committed $apkCount APK(s)$obbNote — waiting for system prompt…", TONE_INFO)
            }
        } catch (t: Throwable) {
            runCatching { session?.close() }
            if (sessionId != -1) {
                runCatching { packageInstaller.abandonSession(sessionId) }
            }
            activeSessionId.set(-1)
            sessionCommitted.set(false)
            isInstalling.set(false)
            val canceled = t is InterruptedException || installCancelRequested.get()
            val msg = if (canceled) {
                "Installation canceled and session abandoned."
            } else {
                "Install error: ${t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName}"
            }
            mainHandler.post {
                if (isDetached.get()) return@post
                progressInstall.visibility = View.GONE
                setInstallStatus(msg, if (canceled) TONE_MUTED else TONE_ERROR)
                updateInstallActionStates()
                applyTheme(isDark)
            }
        }
    }

    private fun postInstallProgress(writtenBytes: Long, expectedBytes: Long, currentIdx: Int, totalCount: Int) {
        mainHandler.post {
            if (isDetached.get() || !isInstalling.get()) return@post
            if (expectedBytes > 0L) {
                val pct = ((writtenBytes * 100L) / expectedBytes).toInt().coerceIn(0, 99)
                progressInstall.isIndeterminate = false
                progressInstall.progress = pct
                setInstallStatus("Streaming split $currentIdx/$totalCount • ${formatBytes(writtenBytes)} ($pct%)", TONE_INFO)
            } else {
                progressInstall.isIndeterminate = true
                setInstallStatus("Streaming split $currentIdx/$totalCount • ${formatBytes(writtenBytes)}", TONE_INFO)
            }
        }
    }

    private fun cancelActiveInstall() {
        if (!isInstalling.get()) {
            currentPreview = null
            tvSelectedPkgName.text = "No package selected"
            tvSelectedPkgMeta.text = "Free app storage: ${formatBytes(queryAvailableBytes())}"
            tvObbWarning.visibility = View.GONE
            setInstallStatus("Selection cleared.", TONE_MUTED)
            updateInstallActionStates()
            applyTheme(isDark)
            return
        }
        installCancelRequested.set(true)
        val sessionId = activeSessionId.get()
        if (sessionId != -1) {
            runCatching { activity.packageManager.packageInstaller.abandonSession(sessionId) }
        }
        activeSessionId.set(-1)
        sessionCommitted.set(false)
        isInstalling.set(false)
        progressInstall.visibility = View.GONE
        setInstallStatus("Installation canceled.", TONE_MUTED)
        updateInstallActionStates()
        applyTheme(isDark)
    }

    private fun runShellCommand(rawCommand: String) {
        val command = rawCommand.trim()
        if (command.isEmpty()) {
            Toast.makeText(activity, "Enter a command first", Toast.LENGTH_SHORT).show()
            return
        }
        if (!isShellRunning.compareAndSet(false, true)) {
            Toast.makeText(activity, "A command is already running — tap Stop first", Toast.LENGTH_SHORT).show()
            return
        }
        shellStopRequested.set(false)
        shellTimedOut.set(false)
        shellTailBuffer.clear()
        lastShellStatusText = "Running: $command"
        tvShellMeta.text = lastShellStatusText
        tvShellOutput.text = "Executing in ${activity.filesDir.absolutePath}…"
        updateShellActionStates()
        applyTheme(isDark)

        shellExecutor.execute {
            val startedMs = System.currentTimeMillis()
            var exitCode = -1
            var launchError: String? = null
            var proc: Process? = null
            try {
                // Working dir set to filesDir so ls -la avoids SELinux denial on /.
                proc = ProcessBuilder("sh", "-c", command)
                    .directory(activity.filesDir)
                    .redirectErrorStream(true)
                    .start()
                activeProcess = proc

                activeWatchdog?.cancel(true)
                activeWatchdog = watchdogExecutor.schedule({
                    shellTimedOut.set(true)
                    runCatching { proc.destroyForcibly() }
                }, SHELL_TIMEOUT_MS, TimeUnit.MILLISECONDS)

                val readBuf = ByteArray(8192)
                var lastUiFlushMs = 0L
                proc.inputStream.use { stream ->
                    while (true) {
                        val read = stream.read(readBuf)
                        if (read <= 0) break
                        shellTailBuffer.append(readBuf, 0, read)
                        val now = System.currentTimeMillis()
                        if (now - lastUiFlushMs >= 150L) {
                            lastUiFlushMs = now
                            val snap = formatShellSnapshot(shellTailBuffer)
                            mainHandler.post {
                                if (!isDetached.get() && isShellRunning.get()) {
                                    tvShellOutput.text = snap
                                    scrollShellOutput.post { scrollShellOutput.fullScroll(View.FOCUS_DOWN) }
                                }
                            }
                        }
                    }
                }
                exitCode = proc.waitFor()
            } catch (t: Throwable) {
                launchError = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
            } finally {
                runCatching { activeWatchdog?.cancel(true) }
                activeWatchdog = null
                runCatching { proc?.destroyForcibly() }
                activeProcess = null
                isShellRunning.set(false)
            }

            val elapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
            val body = formatShellSnapshot(shellTailBuffer)
            val finalOutput = when {
                launchError != null -> "Error: $launchError"
                body.isNotEmpty() -> body
                else -> "(no output)"
            }
            val statusBadge = when {
                shellTimedOut.get() -> "Timed out after 20s"
                shellStopRequested.get() -> "Stopped by user"
                launchError != null -> "Failed to start"
                else -> "Exit $exitCode"
            }
            val truncSuffix = if (shellTailBuffer.wasTruncated) " • tail 256 KB" else ""
            val meta = "$statusBadge • ${elapsedMs} ms • ${formatBytes(shellTailBuffer.totalBytesSeen)}$truncSuffix"
            lastShellOutputText = finalOutput
            lastShellStatusText = meta

            mainHandler.post {
                if (isDetached.get()) return@post
                tvShellMeta.text = meta
                tvShellOutput.text = finalOutput
                updateShellActionStates()
                applyTheme(isDark)
                scrollShellOutput.post { scrollShellOutput.fullScroll(View.FOCUS_DOWN) }
            }
        }
    }

    private fun stopShellCommand(userInitiated: Boolean) {
        if (userInitiated) {
            shellStopRequested.set(true)
        }
        runCatching { activeWatchdog?.cancel(true) }
        activeWatchdog = null
        val proc = activeProcess
        if (proc != null) {
            runCatching { proc.destroyForcibly() }
            if (userInitiated) {
                mainHandler.post {
                    if (!isDetached.get()) {
                        tvShellMeta.text = "Stopping process…"
                    }
                }
            }
        }
    }

    private fun copyShellOutput() {
        val text = lastShellOutputText.ifBlank { tvShellOutput.text?.toString().orEmpty() }
        if (text.isBlank()) return
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText("Ferrite Shell Output", text))
        Toast.makeText(activity, "Shell output copied", Toast.LENGTH_SHORT).show()
    }

    private fun clearShellOutput() {
        shellTailBuffer.clear()
        lastShellOutputText = ""
        lastShellStatusText = "Idle • working dir: app files"
        tvShellMeta.text = lastShellStatusText
        tvShellOutput.text = "Output appears here."
    }

    private fun formatShellSnapshot(tail: TailByteBuffer): String {
        val body = tail.snapshotUtf8()
        return if (tail.wasTruncated) {
            "[...output truncated to last 256 KB...]\n$body"
        } else {
            body
        }
    }

    private fun updateInstallPermissionUi() {
        val granted = canRequestPackageInstallsSafe()
        tvInstallPermBadge.text = if (granted) {
            "Install unknown apps: ALLOWED"
        } else {
            "Install unknown apps: REQUIRED"
        }
        tvInstallPermBadge.setTextColor(
            Color.parseColor(
                if (granted) (if (isDark) "#34D399" else "#059669")
                else (if (isDark) "#FBBF24" else "#B45309")
            )
        )
        btnGrantInstallPerm.visibility = if (granted) View.GONE else View.VISIBLE
    }

    private fun updateInstallActionStates() {
        btnPickPackage.isEnabled = !isInstalling.get() && !isInspecting.get()
        btnInstallPackage.isEnabled = canStartInstall()
        btnCancelInstall.isEnabled = isInstalling.get() || currentPreview != null
        btnCancelInstall.text = if (isInstalling.get()) "Cancel" else "Clear"
    }

    private fun updateShellActionStates() {
        val running = isShellRunning.get()
        btnRunShell.isEnabled = !running
        btnStopShell.isEnabled = running
        themedPresetButtons.forEach { it.isEnabled = !running }
    }

    private fun canStartInstall(): Boolean {
        val preview = currentPreview ?: return false
        return !isInstalling.get() && !isInspecting.get() && preview.errorMessage == null && preview.apkEntryCount > 0
    }

    private fun canRequestPackageInstallsSafe(): Boolean {
        return runCatching { activity.packageManager.canRequestPackageInstalls() }.getOrDefault(true)
    }

    private fun openUnknownAppsSettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${activity.packageName}")
        )
        runCatching { activity.startActivity(intent) }.onFailure {
            Toast.makeText(activity, "Open Settings → Apps → Install unknown apps", Toast.LENGTH_LONG).show()
        }
    }

    private fun setInstallStatus(message: String, tone: Int) {
        lastInstallStatusText = message
        lastInstallTone = tone
        if (uiBuilt) {
            tvInstallStatus.text = message
            applyInstallStatusTone(tone)
        }
    }

    private fun applyInstallStatusTone(tone: Int) {
        val colorHex = when (tone) {
            TONE_OK -> if (isDark) "#34D399" else "#059669"
            TONE_ERROR -> if (isDark) "#F87171" else "#DC2626"
            TONE_INFO -> if (isDark) "#38BDF8" else "#0284C7"
            else -> if (isDark) "#8A8A98" else "#475569"
        }
        tvInstallStatus.setTextColor(Color.parseColor(colorHex))
    }

    private fun hasZipMagicHeader(stream: InputStream): Boolean {
        val header = ByteArray(4)
        var readTotal = 0
        while (readTotal < 4) {
            val r = stream.read(header, readTotal, 4 - readTotal)
            if (r <= 0) break
            readTotal += r
        }
        return readTotal == 4 &&
            header[0] == 0x50.toByte() &&
            header[1] == 0x4B.toByte() &&
            (header[2] == 0x03.toByte() || header[2] == 0x05.toByte() || header[2] == 0x07.toByte())
    }

    private fun sanitizeApkEntryName(rawName: String, usedNames: MutableSet<String>): String {
        val baseOnly = rawName.substringAfterLast('/').substringAfterLast('\\')
        val withoutExt = baseOnly.removeSuffix(".apk").removeSuffix(".APK")
        val cleaned = withoutExt.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_').ifBlank { "split" }
        var candidate = "${cleaned}.apk"
        var suffix = 1
        while (!usedNames.add(candidate.lowercase(Locale.ROOT))) {
            candidate = "${cleaned}_$suffix.apk"
            suffix++
        }
        return candidate
    }

    private fun queryAvailableBytes(): Long {
        return runCatching { StatFs(activity.filesDir.path).availableBytes }.getOrDefault(0L)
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

    private fun createCard(topMargin: Int = 0): LinearLayout {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            this.topMargin = topMargin
        }
        card.layoutParams = lp
        themedCards.add(card)
        return card
    }

    private fun matchWrap(top: Int = 0, bottom: Int = 0): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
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
        private const val IO_BUFFER_BYTES = 64 * 1024
        private const val MAX_INSPECT_ENTRIES = 512
        internal const val MAX_SHELL_OUTPUT_BYTES = 256 * 1024
        private const val SHELL_TIMEOUT_MS = 20_000L

        private const val TONE_MUTED = 0
        private const val TONE_INFO = 1
        private const val TONE_OK = 2
        private const val TONE_ERROR = 3
    }
}
