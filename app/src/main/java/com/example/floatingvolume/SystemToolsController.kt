package com.example.floatingvolume

import android.app.Activity
import android.app.Dialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageInstaller
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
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
    private val onPickPackageDocument: () -> Unit,
    private val prefs: SharedPreferences = FloatingVolumeService.openCanonicalPrefs(activity)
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

    private data class AppEntry(
        val packageName: String,
        val label: String,
        val isFrozen: Boolean,
        val isProtected: Boolean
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
    private val appsExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "FerriteAdbApps").apply { isDaemon = true }
    }
    private val watchdogExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "FerriteShellWatchdog").apply { isDaemon = true }
    }
    private val activeDialogs = CopyOnWriteArrayList<Dialog>()

    private var localAdbEngine: LocalAdbEngine? = null
    private var pairingStatusReceiver: BroadcastReceiver? = null

    private val isDetached = AtomicBoolean(false)
    private val isInspecting = AtomicBoolean(false)
    private val isInstalling = AtomicBoolean(false)
    private val installCancelRequested = AtomicBoolean(false)
    private val activeSessionId = AtomicInteger(-1)
    private val activeAdbInstallSessionId = AtomicInteger(-1)
    private val sessionCommitted = AtomicBoolean(false)

    private val isShellRunning = AtomicBoolean(false)
    private val shellStopRequested = AtomicBoolean(false)
    private val shellTimedOut = AtomicBoolean(false)
    private val adbShellCancelFlag = AtomicBoolean(false)
    @Volatile
    private var activeProcess: Process? = null
    @Volatile
    private var activeWatchdog: ScheduledFuture<*>? = null
    private val shellTailBuffer = TailByteBuffer(MAX_SHELL_OUTPUT_BYTES)

    private var activeMode: Int = MODE_INSTALLER
    private var activeAppFilter: Int = FILTER_USER
    private var isAppsLoading: Boolean = false
    private var loadedApps: List<AppEntry> = emptyList()
    private var appSearchQuery: String = ""

    private var currentPreview: PackagePreview? = null
    private var isDark: Boolean = true
    private var lastAdbNotice: String = ""
    private var lastShellStatusText: String = "Idle • sandbox working dir: app files"
    private var lastShellOutputText: String = ""
    private var lastInstallStatusText: String = "Select an .apk or split bundle (.apks, .xapk, .apkm, .zip)"
    private var lastInstallTone: Int = TONE_MUTED

    private val themedCards = mutableListOf<View>()
    private val themedSubCards = mutableListOf<View>()
    private val themedPrimaryTexts = mutableListOf<TextView>()
    private val themedMutedTexts = mutableListOf<TextView>()
    private val themedSecondaryButtons = mutableListOf<Button>()
    private val themedPresetButtons = mutableListOf<Button>()
    private val modeButtons = mutableListOf<Button>()
    private val appFilterButtons = mutableListOf<Button>()
    private var uiBuilt = false

    // ADB Status Header UI
    private lateinit var tvAdbStatusBadge: TextView
    private lateinit var tvAdbStatusSub: TextView
    private lateinit var btnAdbPair: Button
    private lateinit var btnAdbManualPair: Button
    private lateinit var btnAdbConnectToggle: Button
    private lateinit var btnAdbManualConnect: Button
    private lateinit var btnAdbUnpair: Button

    // Mode Switcher UI
    private lateinit var modeSwitcherScroll: HorizontalScrollView
    private lateinit var appsCardContainer: LinearLayout
    private lateinit var installerCardContainer: LinearLayout
    private lateinit var shellCardContainer: LinearLayout

    // Apps Manager UI
    private lateinit var appFilterScroll: HorizontalScrollView
    private lateinit var etAppSearch: EditText
    private lateinit var btnRefreshApps: Button
    private lateinit var tvAppsSummary: TextView
    private lateinit var appsListContainer: LinearLayout

    // Installer UI references
    private lateinit var tvInstallModeBadge: TextView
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
    private lateinit var tvShellModeBadge: TextView
    private lateinit var tvSandboxNotice: TextView
    private lateinit var presetScrollView: HorizontalScrollView
    private lateinit var presetRow: LinearLayout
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
        if (localAdbEngine == null) {
            localAdbEngine = LocalAdbEngine(activity.applicationContext, prefs)
        }
        registerPairingStatusReceiver()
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
        updateAdbHeaderUi()
        updateModeVisibility()
        rebuildShellPresets()
        updateInstallPermissionUi()
        updateInstallActionStates()
        updateShellActionStates()
        applyTheme(isDark)
    }

    fun isPointInsideInteractiveHorizontal(rawX: Float, rawY: Float): Boolean {
        if (!uiBuilt) return false
        val candidates = listOf<View>(modeSwitcherScroll, appFilterScroll, presetScrollView)
        return candidates.any { v -> v.visibility == View.VISIBLE && isPointInsideView(v, rawX, rawY) }
    }

    private fun isPointInsideView(v: View, rawX: Float, rawY: Float): Boolean {
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        val x = rawX.toInt()
        val y = rawY.toInt()
        return x >= loc[0] && x <= loc[0] + v.width && y >= loc[1] && y <= loc[1] + v.height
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
        val connected = isAdbConnected()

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

        modeButtons.forEachIndexed { idx, btn ->
            val active = idx == activeMode
            btn.background = makeRoundedBg(
                if (active) "#2563EB" else if (dark) "#16161D" else "#F1F5F9",
                if (active) "#3B82F6" else if (dark) "#262D40" else "#CBD5E1",
                10f
            )
            btn.setTextColor(if (active) Color.WHITE else textMuted)
        }

        appFilterButtons.forEachIndexed { idx, btn ->
            val active = idx == activeAppFilter
            btn.background = makeRoundedBg(
                if (active) (if (dark) "#0C4A6E" else "#0284C7") else if (dark) "#121217" else "#F8FAFC",
                if (active) "#0EA5E9" else if (dark) "#262D40" else "#CBD5E1",
                10f
            )
            btn.setTextColor(if (active) Color.WHITE else textMuted)
        }

        btnAdbPair.background = makeRoundedBg("#2563EB", "#3B82F6", 10f)
        btnAdbPair.setTextColor(Color.WHITE)

        btnAdbConnectToggle.background = makeRoundedBg(
            if (connected) "#991B1B" else "#059669",
            if (connected) "#EF4444" else "#10B981",
            10f
        )
        btnAdbConnectToggle.setTextColor(Color.WHITE)

        btnAdbUnpair.background = makeRoundedBg(
            if (dark) "#1E1618" else "#FEE2E2",
            if (dark) "#3A2226" else "#FCA5A5",
            10f
        )
        btnAdbUnpair.setTextColor(Color.parseColor(if (dark) "#FCA5A5" else "#991B1B"))

        btnRefreshApps.background = makeRoundedBg("#2563EB", "#3B82F6", 10f)
        btnRefreshApps.setTextColor(Color.WHITE)

        etAppSearch.background = makeRoundedBg(inputBg, inputStroke, 10f)
        etAppSearch.setTextColor(textPrimary)
        etAppSearch.setHintTextColor(textMuted)

        btnPickPackage.background = makeRoundedBg("#2563EB", "#3B82F6", 10f)
        btnPickPackage.setTextColor(Color.WHITE)

        btnInstallPackage.background = makeRoundedBg(
            if (canStartInstall()) "#059669" else if (dark) "#1A2220" else "#E2E8F0",
            if (canStartInstall()) "#10B981" else if (dark) "#263330" else "#CBD5E1",
            10f
        )
        btnInstallPackage.setTextColor(if (canStartInstall()) Color.WHITE else textMuted)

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

        val badgeBg = if (connected) (if (dark) "#0F2922" else "#DCFCE7") else (if (dark) "#1A1625" else "#FEF3C7")
        val badgeStroke = if (connected) "#10B981" else (if (dark) "#4C3B78" else "#F59E0B")
        val badgeText = Color.parseColor(if (connected) (if (dark) "#6EE7B7" else "#065F46") else (if (dark) "#DDD6FE" else "#92400E"))

        tvInstallModeBadge.background = makeRoundedBg(badgeBg, badgeStroke, 10f)
        tvInstallModeBadge.setTextColor(badgeText)
        tvShellModeBadge.background = makeRoundedBg(badgeBg, badgeStroke, 10f)
        tvShellModeBadge.setTextColor(badgeText)

        tvSandboxNotice.background = makeRoundedBg(
            if (connected) (if (dark) "#0F2922" else "#DCFCE7") else (if (dark) "#1A1625" else "#FEF3C7"),
            if (connected) "#10B981" else (if (dark) "#4C3B78" else "#F59E0B"),
            10f
        )
        tvSandboxNotice.setTextColor(
            Color.parseColor(if (connected) (if (dark) "#A7F3D0" else "#065F46") else (if (dark) "#DDD6FE" else "#92400E"))
        )

        tvObbWarning.background = makeRoundedBg(
            if (dark) "#231B12" else "#FEF3C7",
            if (dark) "#785322" else "#F59E0B",
            10f
        )
        tvObbWarning.setTextColor(Color.parseColor(if (dark) "#FCD34D" else "#92400E"))

        tvShellOutput.setTextColor(Color.parseColor(if (dark) "#C7F9CC" else "#0F172A"))
        applyInstallStatusTone(lastInstallTone)
        updateAdbStatusBadgeColor()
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
        activeMode = MODE_INSTALLER
        updateModeVisibility()
        isInspecting.set(true)
        currentPreview = null
        tvSelectedPkgName.text = displayNameHint?.takeIf { it.isNotBlank() }?.let { "Scanning $it…" } ?: "Scanning package…"
        tvSelectedPkgMeta.text = "Reading archive headers safely off the main thread…"
        tvObbWarning.visibility = View.GONE
        setInstallStatus("Inspecting selected document…", TONE_INFO)
        updateInstallActionStates()
        applyTheme(isDark)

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
        unregisterPairingStatusReceiver()
        stopShellCommand(userInitiated = false)
        installCancelRequested.set(true)

        val pendingSession = activeSessionId.get()
        if (pendingSession != -1 && !sessionCommitted.get()) {
            runCatching { activity.packageManager.packageInstaller.abandonSession(pendingSession) }
            activeSessionId.set(-1)
        }

        val pendingAdbSid = activeAdbInstallSessionId.getAndSet(-1)
        if (pendingAdbSid > 0) {
            runCatching {
                localAdbEngine?.executeShellV2("pm install-abandon $pendingAdbSid", timeoutMs = 4_000L)
            }
        }

        activeDialogs.forEach { d -> runCatching { if (d.isShowing) d.dismiss() } }
        activeDialogs.clear()
        runCatching { activeWatchdog?.cancel(true) }
        runCatching { localAdbEngine?.shutdown() }
        localAdbEngine = null
        runCatching { ioExecutor.shutdownNow() }
        runCatching { shellExecutor.shutdownNow() }
        runCatching { appsExecutor.shutdownNow() }
        runCatching { watchdogExecutor.shutdownNow() }
    }

    fun getLocalAdbEngine(): LocalAdbEngine? = localAdbEngine

    private fun isAdbConnected(): Boolean = localAdbEngine?.isConnected() == true
    private fun isAdbSupported(): Boolean = localAdbEngine?.isPlatformSupported() == true
    private fun isAdbPaired(): Boolean = localAdbEngine?.hasPairedIdentity() == true

    private fun registerPairingStatusReceiver() {
        if (pairingStatusReceiver != null) return
        val rx = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (isDetached.get()) return
                val msg = intent.getStringExtra(AdbPairingService.EXTRA_STATUS_MESSAGE).orEmpty()
                if (msg.isNotBlank()) {
                    lastAdbNotice = msg
                    mainHandler.post {
                        if (!isDetached.get()) {
                            updateAdbHeaderUi()
                            applyTheme(isDark)
                        }
                    }
                }
            }
        }
        pairingStatusReceiver = rx
        val filter = IntentFilter(AdbPairingService.ACTION_PAIRING_STATUS)
        runCatching {
            ContextCompat.registerReceiver(activity, rx, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        }
    }

    private fun unregisterPairingStatusReceiver() {
        pairingStatusReceiver?.let { rx ->
            runCatching { activity.unregisterReceiver(rx) }
        }
        pairingStatusReceiver = null
    }

    private fun buildUi() {
        hostContainer.removeAllViews()
        themedCards.clear()
        themedSubCards.clear()
        themedPrimaryTexts.clear()
        themedMutedTexts.clear()
        themedSecondaryButtons.clear()
        themedPresetButtons.clear()
        modeButtons.clear()
        appFilterButtons.clear()

        // CARD 0: Local Wireless ADB Status Header
        val adbCard = createCard()
        hostContainer.addView(adbCard)

        val adbTitleRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val adbTitle = TextView(activity).apply {
            text = "Local Wireless ADB"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        themedPrimaryTexts.add(adbTitle)
        adbTitleRow.addView(adbTitle)

        tvAdbStatusBadge = TextView(activity).apply {
            text = "Not Paired"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            fontFeatureSettings = "tnum"
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        adbTitleRow.addView(tvAdbStatusBadge)
        adbCard.addView(adbTitleRow)

        tvAdbStatusSub = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(0, dp(6), 0, dp(10))
        }
        themedMutedTexts.add(tvAdbStatusSub)
        adbCard.addView(tvAdbStatusSub)

        val pairRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        btnAdbPair = Button(activity).apply {
            isAllCaps = false
            text = "Pair"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { startNotificationPairingFlow() }
        }
        btnAdbManualPair = Button(activity).apply {
            isAllCaps = false
            text = "Manual Pair"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { showManualPairDialog() }
        }
        themedSecondaryButtons.add(btnAdbManualPair)
        pairRow.addView(btnAdbPair, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        pairRow.addView(btnAdbManualPair, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        adbCard.addView(pairRow, matchWrap(bottom = dp(6)))

        val connRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        btnAdbConnectToggle = Button(activity).apply {
            isAllCaps = false
            text = "Connect"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { onConnectToggleClicked() }
        }
        btnAdbManualConnect = Button(activity).apply {
            isAllCaps = false
            text = "Port…"
            minWidth = dp(72)
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { showManualConnectDialog() }
        }
        btnAdbUnpair = Button(activity).apply {
            isAllCaps = false
            text = "Unpair"
            minWidth = dp(76)
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { confirmUnpairDialog() }
        }
        themedSecondaryButtons.add(btnAdbManualConnect)
        connRow.addView(btnAdbConnectToggle, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f).apply { marginEnd = dp(6) })
        connRow.addView(btnAdbManualConnect, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) })
        connRow.addView(btnAdbUnpair, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        adbCard.addView(connRow, matchWrap())

        // MODE SWITCHER: Apps | Installer | Shell
        modeSwitcherScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            tag = "storage_interactive_horizontal"
        }
        val modeRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(2))
        }
        val modeLabels = listOf("Apps", "Installer", "Shell")
        modeLabels.forEachIndexed { idx, label ->
            val btn = Button(activity).apply {
                isAllCaps = false
                text = label
                minWidth = dp(102)
                minHeight = dp(48)
                setPadding(dp(14), dp(6), dp(14), dp(6))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTypeface(null, Typeface.BOLD)
                setOnClickListener {
                    activeMode = idx
                    updateModeVisibility()
                    if (idx == MODE_APPS && isAdbConnected() && loadedApps.isEmpty() && !isAppsLoading) {
                        loadInstalledApps()
                    }
                    rebuildShellPresets()
                    applyTheme(isDark)
                }
            }
            modeButtons.add(btn)
            modeRow.addView(btn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (idx < modeLabels.lastIndex) marginEnd = dp(8)
            })
        }
        modeSwitcherScroll.addView(modeRow)
        hostContainer.addView(modeSwitcherScroll, matchWrap(bottom = dp(6)))

        // CARD 1: Apps Manager (UID 2000)
        appsCardContainer = createCard(topMargin = dp(6))
        hostContainer.addView(appsCardContainer)
        buildAppsCard(appsCardContainer)

        // CARD 2: APK & Split-APK Installer (Silent UID 2000 or Native PackageInstaller fallback)
        installerCardContainer = createCard(topMargin = dp(6))
        hostContainer.addView(installerCardContainer)
        buildInstallerCard(installerCardContainer)

        // CARD 3: Shell Runner (UID 2000 or sandbox sh fallback)
        shellCardContainer = createCard(topMargin = dp(6))
        hostContainer.addView(shellCardContainer)
        buildShellCard(shellCardContainer)
    }

    private fun buildAppsCard(card: LinearLayout) {
        val title = TextView(activity).apply {
            text = "App Manager (UID 2000)"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(null, Typeface.BOLD)
        }
        themedPrimaryTexts.add(title)
        card.addView(title)

        val sub = TextView(activity).apply {
            text = "Instant freeze/unfreeze and force stop. Clear data and uninstall always ask to confirm. Core system packages and Ferrite are protected."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(4), 0, dp(8))
        }
        themedMutedTexts.add(sub)
        card.addView(sub)

        appFilterScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            tag = "storage_interactive_horizontal"
        }
        val filterRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val filters = listOf("User (-3)", "System (-s)", "Frozen (-d)")
        filters.forEachIndexed { idx, label ->
            val btn = Button(activity).apply {
                isAllCaps = false
                text = label
                minWidth = dp(92)
                minHeight = dp(48)
                setPadding(dp(12), dp(4), dp(12), dp(4))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                setOnClickListener {
                    activeAppFilter = idx
                    applyTheme(isDark)
                    if (isAdbConnected()) loadInstalledApps()
                }
            }
            appFilterButtons.add(btn)
            filterRow.addView(btn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (idx < filters.lastIndex) marginEnd = dp(6)
            })
        }
        appFilterScroll.addView(filterRow)
        card.addView(appFilterScroll, matchWrap(bottom = dp(8)))

        val searchRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        etAppSearch = EditText(activity).apply {
            hint = "Filter by app name or package ID"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minHeight = dp(48)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    appSearchQuery = s?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
                    renderAppsList()
                }
            })
        }
        btnRefreshApps = Button(activity).apply {
            isAllCaps = false
            text = "Load"
            minWidth = dp(76)
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { loadInstalledApps() }
        }
        searchRow.addView(etAppSearch, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        searchRow.addView(btnRefreshApps, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        card.addView(searchRow, matchWrap(bottom = dp(6)))

        tvAppsSummary = TextView(activity).apply {
            text = "Connect Wireless ADB above to manage installed apps."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(0, dp(2), 0, dp(8))
        }
        themedMutedTexts.add(tvAppsSummary)
        card.addView(tvAppsSummary)

        appsListContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        card.addView(appsListContainer, matchWrap())
    }

    private fun buildInstallerCard(installerCard: LinearLayout) {
        val installerTitle = TextView(activity).apply {
            text = "APK & Split-APK Installer"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(null, Typeface.BOLD)
        }
        themedPrimaryTexts.add(installerTitle)
        installerCard.addView(installerTitle)

        tvInstallModeBadge = TextView(activity).apply {
            text = "Sandbox mode · Native PackageInstaller"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(dp(10), dp(7), dp(10), dp(7))
        }
        installerCard.addView(tvInstallModeBadge, matchWrap(top = dp(6), bottom = dp(8)))

        val installerSub = TextView(activity).apply {
            text = "Supports .apk and split bundles (.apks, .xapk, .apkm, .zip). Uses silent UID 2000 streaming when connected, or Android PackageInstaller when disconnected."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, 0, 0, dp(10))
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

        val installActionsRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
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
        installActionsRow.addView(btnInstallPackage, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        installActionsRow.addView(btnCancelInstall, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        installerCard.addView(installActionsRow, matchWrap())
    }

    private fun buildShellCard(shellCard: LinearLayout) {
        val shellTitle = TextView(activity).apply {
            text = "Diagnostics & ADB Shell"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(null, Typeface.BOLD)
        }
        themedPrimaryTexts.add(shellTitle)
        shellCard.addView(shellTitle)

        tvShellModeBadge = TextView(activity).apply {
            text = "Sandbox sh runner"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(dp(10), dp(7), dp(10), dp(7))
        }
        shellCard.addView(tvShellModeBadge, matchWrap(top = dp(6), bottom = dp(8)))

        tvSandboxNotice = TextView(activity).apply {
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
        presetRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        presetScrollView.addView(presetRow)
        shellCard.addView(presetScrollView, matchWrap(bottom = dp(10)))
        rebuildShellPresets()

        etShellCommand = EditText(activity).apply {
            hint = "Enter shell command (e.g. id)"
            setText("id")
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

        val runRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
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

        runRow.addView(btnRunShell, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.1f).apply { marginEnd = dp(6) })
        runRow.addView(btnStopShell, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        runRow.addView(btnCopyShellOutput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) })
        runRow.addView(btnClearShellOutput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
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
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(220))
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

    private fun updateAdbHeaderUi() {
        val supported = isAdbSupported()
        val connected = isAdbConnected()
        val paired = isAdbPaired()
        val rememberedPort = localAdbEngine?.getRememberedPort() ?: 0

        if (!supported) {
            tvAdbStatusBadge.text = "API 31+ Required"
            tvAdbStatusSub.text = "Android 12+ (API 31+) required for TLS 1.3 Wireless Debugging. Native Installer & Sandbox Shell remain active."
            btnAdbPair.isEnabled = false
            btnAdbManualPair.isEnabled = false
            btnAdbConnectToggle.isEnabled = false
            btnAdbManualConnect.isEnabled = false
            btnAdbUnpair.isEnabled = false
            tvInstallModeBadge.text = "Sandbox mode · Native PackageInstaller"
            tvShellModeBadge.text = "Sandbox sh runner"
            tvSandboxNotice.text = "Sandbox notice: Runs as an unprivileged app process inside filesDir. Android 12+ is required for Wireless Debugging UID 2000."
            return
        }

        btnAdbPair.isEnabled = !connected
        btnAdbManualPair.isEnabled = !connected
        btnAdbConnectToggle.isEnabled = paired || connected
        btnAdbConnectToggle.text = if (connected) "Disconnect" else "Connect"
        btnAdbManualConnect.isEnabled = paired && !connected
        btnAdbUnpair.isEnabled = paired

        when {
            connected -> {
                tvAdbStatusBadge.text = "Connected · UID 2000"
                val ep = localAdbEngine?.connectedEndpoint.orEmpty().ifBlank { "127.0.0.1" }
                tvAdbStatusSub.text = lastAdbNotice.ifBlank { "Active session on $ep · Raw streaming & App Manager unlocked." }
                tvInstallModeBadge.text = "UID 2000 Silent Installer (shell,v2,raw)"
                tvShellModeBadge.text = "Privileged UID 2000 Shell"
                tvSandboxNotice.text = "Connected to Wireless Debugging (UID 2000). Commands run with shell privileges (pm, dumpsys, wm, settings, logcat, id) and 256 KB tail-safe cap."
            }
            paired -> {
                tvAdbStatusBadge.text = "Paired"
                val portNote = if (rememberedPort in 1..65535) "Remembered port: $rememberedPort (mDNS fallback enabled)." else "Tap Connect to discover active Wireless Debugging port."
                tvAdbStatusSub.text = lastAdbNotice.ifBlank { portNote }
                tvInstallModeBadge.text = "Sandbox mode · Native PackageInstaller"
                tvShellModeBadge.text = "Sandbox sh runner"
                tvSandboxNotice.text = "Disconnected: Falling back to unprivileged sandbox sh inside filesDir. Connect Wireless ADB above to unlock pm, dumpsys, wm, settings, and App Manager."
            }
            else -> {
                tvAdbStatusBadge.text = "Not Paired"
                tvAdbStatusSub.text = lastAdbNotice.ifBlank { "Tap Pair to enter the 6-digit Wireless Debugging code from Android Settings." }
                tvInstallModeBadge.text = "Sandbox mode · Native PackageInstaller"
                tvShellModeBadge.text = "Sandbox sh runner"
                tvSandboxNotice.text = "Sandbox notice: Runs inside app files directory as an unprivileged app process. Pair & connect Wireless ADB above for UID 2000 privileges."
            }
        }
    }

    private fun updateAdbStatusBadgeColor() {
        val connected = isAdbConnected()
        val paired = isAdbPaired()
        val supported = isAdbSupported()
        val bgHex = when {
            !supported -> if (isDark) "#231B12" else "#FEF3C7"
            connected -> if (isDark) "#0F2922" else "#DCFCE7"
            paired -> if (isDark) "#132229" else "#E0F2FE"
            else -> if (isDark) "#16161D" else "#F1F5F9"
        }
        val strokeHex = when {
            !supported -> "#F59E0B"
            connected -> "#10B981"
            paired -> "#0284C7"
            else -> if (isDark) "#262D40" else "#CBD5E1"
        }
        val txtHex = when {
            !supported -> if (isDark) "#FCD34D" else "#92400E"
            connected -> if (isDark) "#6EE7B7" else "#065F46"
            paired -> if (isDark) "#38BDF8" else "#0369A1"
            else -> if (isDark) "#8A8A98" else "#475569"
        }
        tvAdbStatusBadge.background = makeRoundedBg(bgHex, strokeHex, 99f)
        tvAdbStatusBadge.setTextColor(Color.parseColor(txtHex))
    }

    private fun updateModeVisibility() {
        appsCardContainer.visibility = if (activeMode == MODE_APPS) View.VISIBLE else View.GONE
        installerCardContainer.visibility = if (activeMode == MODE_INSTALLER) View.VISIBLE else View.GONE
        shellCardContainer.visibility = if (activeMode == MODE_SHELL) View.VISIBLE else View.GONE
    }

    private fun rebuildShellPresets() {
        if (!uiBuilt) return
        presetRow.removeAllViews()
        themedPresetButtons.clear()
        val presets = if (isAdbConnected()) {
            listOf(
                "id" to "id",
                "User Apps" to "pm list packages -3",
                "Battery" to "dumpsys battery",
                "Display" to "wm size",
                "ADB Wifi" to "settings get global adb_wifi_enabled",
                "Logcat (50)" to "logcat -d -t 50"
            )
        } else {
            listOf(
                "Android Ver" to "getprop ro.build.version.release",
                "Disk (df -h)" to "df -h",
                "Uptime" to "uptime",
                "Kernel" to "uname -a",
                "Memory" to "cat /proc/meminfo",
                "Files (ls)" to "ls -la"
            )
        }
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
            presetRow.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (idx < presets.lastIndex) marginEnd = dp(6)
            })
        }
    }

    // ---- Local ADB Pairing & Connection Flows ----

    private fun startNotificationPairingFlow() {
        if (!isAdbSupported()) return
        lastAdbNotice = "Starting pairing notification — open Wireless debugging → Pair device with pairing code."
        updateAdbHeaderUi()
        runCatching { AdbPairingService.startPairingSearch(activity) }.onFailure {
            lastAdbNotice = "Notification service unavailable — use Manual Pair."
            updateAdbHeaderUi()
        }
        openDeveloperOptionsSafe()
    }

    private fun openDeveloperOptionsSafe() {
        val devIntent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { activity.startActivity(devIntent) }.onFailure {
            Toast.makeText(activity, "Open Settings → Developer options → Wireless debugging", Toast.LENGTH_LONG).show()
        }
    }

    private fun showManualPairDialog() {
        if (!isAdbSupported()) return
        val dialog = createThemedDialog("Manual Wireless Pairing")
        val body = dialog.findViewById<LinearLayout>(DIALOG_BODY_ID)

        val hint = makeDialogMutedText("Open Settings → Developer options → Wireless debugging → Pair device with pairing code, then enter the pairing port and 6-digit code.")
        body.addView(hint, matchWrap(bottom = dp(10)))

        val etHost = makeDialogInput("Host (default 127.0.0.1)", LocalAdbEngine.LOOPBACK_HOST, InputType.TYPE_CLASS_TEXT)
        val etPort = makeDialogInput("Pairing port (e.g. 37123)", "", InputType.TYPE_CLASS_NUMBER)
        val etCode = makeDialogInput("6-digit pairing code", "", InputType.TYPE_CLASS_NUMBER)
        body.addView(etHost, matchWrap(bottom = dp(8)))
        body.addView(etPort, matchWrap(bottom = dp(8)))
        body.addView(etCode, matchWrap(bottom = dp(12)))

        val tvErr = makeDialogMutedText("").apply { visibility = View.GONE }
        body.addView(tvErr, matchWrap(bottom = dp(8)))

        val actions = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val btnCancel = makeDialogButton("Cancel", primary = false) { dialog.dismiss() }
        val btnPairNow = makeDialogButton("Pair Now", primary = true) {
            val host = etHost.text.toString().trim().ifBlank { LocalAdbEngine.LOOPBACK_HOST }
            val port = etPort.text.toString().trim().toIntOrNull() ?: 0
            val code = etCode.text.toString().trim()
            if (port !in 1..65535 || !code.matches(Regex("^\\d{6}$"))) {
                tvErr.visibility = View.VISIBLE
                tvErr.setTextColor(Color.parseColor("#EF4444"))
                tvErr.text = "Enter a valid port (1–65535) and exact 6-digit code."
                return@makeDialogButton
            }
            tvErr.visibility = View.VISIBLE
            tvErr.setTextColor(Color.parseColor("#38BDF8"))
            tvErr.text = "Pairing with $host:$port…"
            localAdbEngine?.pairManual(host, port, code) { result ->
                mainHandler.post {
                    if (isDetached.get()) return@post
                    when (result) {
                        is LocalAdbEngine.PairingResult.Success -> {
                            lastAdbNotice = "Paired (${result.keyFingerprint}). Tap Connect to start UID 2000 session."
                            Toast.makeText(activity, "Paired with Wireless Debugging", Toast.LENGTH_SHORT).show()
                            dialog.dismiss()
                            refresh()
                        }
                        is LocalAdbEngine.PairingResult.Error -> {
                            tvErr.setTextColor(Color.parseColor("#EF4444"))
                            tvErr.text = result.message
                            lastAdbNotice = result.message
                            updateAdbHeaderUi()
                        }
                    }
                }
            }
        }
        actions.addView(btnCancel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        actions.addView(btnPairNow, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        body.addView(actions, matchWrap())
        showTrackedDialog(dialog)
    }

    private fun onConnectToggleClicked() {
        val engine = localAdbEngine ?: return
        if (engine.isConnected()) {
            engine.disconnect()
            loadedApps = emptyList()
            renderAppsList()
            lastAdbNotice = "Disconnected from Wireless Debugging."
            refresh()
            return
        }
        lastAdbNotice = "Connecting (trying remembered port, then mDNS)…"
        updateAdbHeaderUi()
        engine.connect { result ->
            mainHandler.post {
                if (isDetached.get()) return@post
                when (result) {
                    is LocalAdbEngine.ConnectResult.Connected -> {
                        lastAdbNotice = "Connected to ${result.endpoint} (${result.banner.take(40)})."
                        Toast.makeText(activity, "Connected · UID 2000", Toast.LENGTH_SHORT).show()
                        refresh()
                        if (activeMode == MODE_APPS) loadInstalledApps()
                    }
                    is LocalAdbEngine.ConnectResult.Error -> {
                        lastAdbNotice = result.message
                        refresh()
                    }
                }
            }
        }
    }

    private fun showManualConnectDialog() {
        val engine = localAdbEngine ?: return
        val dialog = createThemedDialog("Connect Wireless ADB Port")
        val body = dialog.findViewById<LinearLayout>(DIALOG_BODY_ID)
        body.addView(
            makeDialogMutedText("Enter the IP and Port shown on the main Wireless debugging screen (not the pairing dialog)."),
            matchWrap(bottom = dp(10))
        )
        val etHost = makeDialogInput("Host", engine.getRememberedHost(), InputType.TYPE_CLASS_TEXT)
        val remembered = engine.getRememberedPort()
        val etPort = makeDialogInput("Connect port", if (remembered > 0) remembered.toString() else "", InputType.TYPE_CLASS_NUMBER)
        val tvErr = makeDialogMutedText("").apply { visibility = View.GONE }
        body.addView(etHost, matchWrap(bottom = dp(8)))
        body.addView(etPort, matchWrap(bottom = dp(8)))
        body.addView(tvErr, matchWrap(bottom = dp(10)))

        val actions = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val btnCancel = makeDialogButton("Cancel", primary = false) { dialog.dismiss() }
        val btnGo = makeDialogButton("Connect", primary = true) {
            val host = etHost.text.toString().trim().ifBlank { LocalAdbEngine.LOOPBACK_HOST }
            val port = etPort.text.toString().trim().toIntOrNull() ?: 0
            if (port !in 1..65535) {
                tvErr.visibility = View.VISIBLE
                tvErr.setTextColor(Color.parseColor("#EF4444"))
                tvErr.text = "Enter a valid connect port (1–65535)."
                return@makeDialogButton
            }
            tvErr.visibility = View.VISIBLE
            tvErr.setTextColor(Color.parseColor("#38BDF8"))
            tvErr.text = "Connecting to $host:$port…"
            engine.connectManual(host, port) { result ->
                mainHandler.post {
                    if (isDetached.get()) return@post
                    when (result) {
                        is LocalAdbEngine.ConnectResult.Connected -> {
                            lastAdbNotice = "Connected to ${result.endpoint}."
                            dialog.dismiss()
                            refresh()
                            if (activeMode == MODE_APPS) loadInstalledApps()
                        }
                        is LocalAdbEngine.ConnectResult.Error -> {
                            tvErr.setTextColor(Color.parseColor("#EF4444"))
                            tvErr.text = result.message
                        }
                    }
                }
            }
        }
        actions.addView(btnCancel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        actions.addView(btnGo, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        body.addView(actions, matchWrap())
        showTrackedDialog(dialog)
    }

    private fun confirmUnpairDialog() {
        showConfirmDialog(
            title = "Unpair & Delete ADB Key?",
            message = "This disconnects Wireless Debugging and permanently deletes Ferrite's local RSA-2048 identity from noBackupFilesDir/adb_identity/. You will need to pair again to reconnect.",
            confirmLabel = "Unpair & Delete",
            danger = true
        ) {
            localAdbEngine?.disconnect()
            AdbKeyStore.clearIdentity(activity.applicationContext)
            prefs.edit()
                .remove(LocalAdbEngine.PREF_LAST_HOST)
                .remove(LocalAdbEngine.PREF_LAST_PORT)
                .apply()
            loadedApps = emptyList()
            renderAppsList()
            lastAdbNotice = "Unpaired and removed local ADB identity key."
            refresh()
        }
    }

    // ---- UID 2000 App Manager + Permissions & AppOps ----

    private fun loadInstalledApps() {
        val engine = localAdbEngine ?: return
        if (!engine.isConnected()) {
            tvAppsSummary.text = "Connect Wireless ADB above to manage installed apps."
            return
        }
        if (isAppsLoading) return
        isAppsLoading = true
        btnRefreshApps.isEnabled = false
        val flag = when (activeAppFilter) {
            FILTER_SYSTEM -> "-s"
            FILTER_FROZEN -> "-d"
            else -> "-3"
        }
        tvAppsSummary.text = "Querying pm list packages $flag…"
        appsExecutor.execute {
            val res = engine.executeShellV2("pm list packages $flag", timeoutMs = 15_000L)
            val frozenSet = if (activeAppFilter == FILTER_FROZEN) {
                emptySet()
            } else {
                val fRes = engine.executeShellV2("pm list packages -d", timeoutMs = 12_000L)
                parsePackageList(fRes.stdout).toSet()
            }
            val pkgs = parsePackageList(res.stdout)
            val pm = activity.packageManager
            val entries = pkgs.map { p ->
                val label = runCatching {
                    val info = pm.getApplicationInfo(p, 0)
                    pm.getApplicationLabel(info).toString()
                }.getOrDefault(p)
                AppEntry(
                    packageName = p,
                    label = label,
                    isFrozen = activeAppFilter == FILTER_FROZEN || frozenSet.contains(p),
                    isProtected = LocalAdbEngine.isProtectedSystemPackage(p, activity.packageName)
                )
            }.sortedBy { it.label.lowercase(Locale.ROOT) }

            mainHandler.post {
                isAppsLoading = false
                btnRefreshApps.isEnabled = true
                if (isDetached.get()) return@post
                if (res.errorMessage != null || res.exitCode != 0) {
                    tvAppsSummary.text = "Failed to list apps: ${res.errorMessage ?: res.stderr.ifBlank { "exit ${res.exitCode}" }}"
                } else {
                    loadedApps = entries
                    renderAppsList()
                }
            }
        }
    }

    private fun parsePackageList(raw: String): List<String> =
        raw.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("package:") }
            .map { it.removePrefix("package:").trim() }
            .filter { LocalAdbEngine.validatePackageName(it) }
            .distinct()
            .toList()

    private fun renderAppsList() {
        if (!uiBuilt) return
        appsListContainer.removeAllViews()
        if (!isAdbConnected()) {
            tvAppsSummary.text = "Connect Wireless ADB above to manage installed apps."
            return
        }
        val filtered = if (appSearchQuery.isEmpty()) loadedApps else loadedApps.filter {
            it.label.lowercase(Locale.ROOT).contains(appSearchQuery) ||
                it.packageName.lowercase(Locale.ROOT).contains(appSearchQuery)
        }
        val filterName = when (activeAppFilter) {
            FILTER_SYSTEM -> "system"
            FILTER_FROZEN -> "frozen"
            else -> "user"
        }
        tvAppsSummary.text = "Showing ${filtered.size} / ${loadedApps.size} $filterName package(s)"
        val textPrimary = Color.parseColor(if (isDark) "#F2F2F5" else "#0F172A")
        val textMuted = Color.parseColor(if (isDark) "#8A8A98" else "#475569")

        filtered.take(120).forEach { app ->
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = makeRoundedBg(if (isDark) "#16161D" else "#F1F5F9", if (isDark) "#23232E" else "#CBD5E1", 12f)
            }
            val header = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val nameBox = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            nameBox.addView(TextView(activity).apply {
                text = app.label
                setTextColor(textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTypeface(null, Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            nameBox.addView(TextView(activity).apply {
                text = app.packageName
                setTextColor(textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.MONOSPACE
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
            })
            header.addView(nameBox)
            if (app.isProtected) {
                header.addView(TextView(activity).apply {
                    text = "Protected"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                    setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                    setTextColor(Color.parseColor(if (isDark) "#FCD34D" else "#92400E"))
                    background = makeRoundedBg(if (isDark) "#231B12" else "#FEF3C7", "#F59E0B", 99f)
                    setPadding(dp(8), dp(3), dp(8), dp(3))
                })
            } else if (app.isFrozen) {
                header.addView(TextView(activity).apply {
                    text = "Frozen"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                    setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                    setTextColor(Color.parseColor(if (isDark) "#38BDF8" else "#0369A1"))
                    background = makeRoundedBg(if (isDark) "#132229" else "#E0F2FE", "#0284C7", 99f)
                    setPadding(dp(8), dp(3), dp(8), dp(3))
                })
            }
            row.addView(header)

            val btns1 = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(8), 0, 0)
            }
            val btnFreeze = makeAppActionButton(if (app.isFrozen) "Unfreeze" else "Freeze", enabled = !app.isProtected, danger = false) {
                val cmd = if (app.isFrozen) "pm enable" else "pm disable-user --user 0"
                runPrivilegedPackageAction(app, cmd, if (app.isFrozen) "Unfroze" else "Froze", reloadAfter = true)
            }
            val btnStop = makeAppActionButton("Stop", enabled = !app.isProtected, danger = false) {
                runPrivilegedPackageAction(app, "am force-stop", "Force stopped", reloadAfter = false)
            }
            val btnPerms = makeAppActionButton("Perms", enabled = true, danger = false) {
                showPermissionsAndAppOpsDialog(app)
            }
            btns1.addView(btnFreeze, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
            btns1.addView(btnStop, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
            btns1.addView(btnPerms, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(btns1)

            val btns2 = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(6), 0, 0)
            }
            val btnClear = makeAppActionButton("Clear Data", enabled = !app.isProtected, danger = true) {
                showConfirmDialog(
                    title = "Clear App Data?",
                    message = "This wipes all saved data, logins, and cache for ${app.label} (${app.packageName}). This cannot be undone.",
                    confirmLabel = "Clear Data",
                    danger = true
                ) {
                    runPrivilegedPackageAction(app, "pm clear", "Cleared data for", reloadAfter = false)
                }
            }
            val btnUninstall = makeAppActionButton("Uninstall", enabled = !app.isProtected, danger = true) {
                showConfirmDialog(
                    title = "Uninstall for User 0?",
                    message = "Removes ${app.label} (${app.packageName}) for the current user profile.",
                    confirmLabel = "Uninstall",
                    danger = true
                ) {
                    runPrivilegedPackageAction(app, "pm uninstall --user 0", "Uninstalled", reloadAfter = true)
                }
            }
            btns2.addView(btnClear, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
            btns2.addView(btnUninstall, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(btns2)

            appsListContainer.addView(row, matchWrap(bottom = dp(8)))
        }
        if (filtered.size > 120) {
            val moreNote = TextView(activity).apply {
                text = "Showing first 120 results — refine search to filter further."
                setTextColor(textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setPadding(0, dp(4), 0, dp(4))
            }
            appsListContainer.addView(moreNote)
        }
    }

    private fun runPrivilegedPackageAction(app: AppEntry, baseCmd: String, verb: String, reloadAfter: Boolean) {
        val engine = localAdbEngine ?: return
        if (!engine.isConnected()) {
            Toast.makeText(activity, "Wireless ADB disconnected", Toast.LENGTH_SHORT).show()
            return
        }
        if (!LocalAdbEngine.validatePackageName(app.packageName) ||
            LocalAdbEngine.isProtectedSystemPackage(app.packageName, activity.packageName)
        ) {
            Toast.makeText(activity, "Blocked: protected or invalid package ID", Toast.LENGTH_LONG).show()
            return
        }
        val quoted = LocalAdbEngine.shellSingleQuote(app.packageName)
        appsExecutor.execute {
            val res = engine.executeShellV2("$baseCmd $quoted", timeoutMs = 15_000L)
            mainHandler.post {
                if (isDetached.get()) return@post
                if (res.exitCode == 0 && res.errorMessage == null) {
                    Toast.makeText(activity, "$verb ${app.label}", Toast.LENGTH_SHORT).show()
                    if (reloadAfter) loadInstalledApps()
                } else {
                    val err = res.stderr.ifBlank { res.stdout }.ifBlank { res.errorMessage ?: "exit ${res.exitCode}" }.take(120)
                    Toast.makeText(activity, "Action failed: $err", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun showPermissionsAndAppOpsDialog(app: AppEntry) {
        val engine = localAdbEngine ?: return
        if (!LocalAdbEngine.validatePackageName(app.packageName)) return
        val dialog = createThemedDialog("Permissions & AppOps · ${app.label}")
        val body = dialog.findViewById<LinearLayout>(DIALOG_BODY_ID)
        val status = makeDialogMutedText("Loading runtime permissions and AppOps for ${app.packageName}…")
        body.addView(status, matchWrap(bottom = dp(8)))

        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(360))
        }
        val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(content)
        body.addView(scroll, matchWrap(bottom = dp(10)))

        val btnClose = makeDialogButton("Close", primary = false) { dialog.dismiss() }
        body.addView(btnClose, matchWrap())
        showTrackedDialog(dialog)

        val quotedPkg = LocalAdbEngine.shellSingleQuote(app.packageName)
        val protectedPkg = LocalAdbEngine.isProtectedSystemPackage(app.packageName, activity.packageName)
        appsExecutor.execute {
            val dumpRes = engine.executeShellV2("dumpsys package $quotedPkg", timeoutMs = 15_000L)
            val opsRes = engine.executeShellV2("cmd appops get $quotedPkg", timeoutMs = 12_000L)
            val runtimePerms = parseRuntimePermissions(dumpRes.stdout)
            val commonOps = listOf("RUN_IN_BACKGROUND", "SYSTEM_ALERT_WINDOW", "CAMERA", "RECORD_AUDIO", "POST_NOTIFICATION")
            val opStates = parseAppOps(opsRes.stdout, commonOps)

            mainHandler.post {
                if (isDetached.get() || !dialog.isShowing) return@post
                status.text = if (protectedPkg) "Read-only for protected system package." else "Toggle permissions or AppOps (risky revokes ask to confirm)."
                content.removeAllViews()

                content.addView(makeDialogSectionHeader("Common AppOps"))
                commonOps.forEach { op ->
                    val mode = opStates[op] ?: "default"
                    val isAllowed = mode == "allow" || mode == "default"
                    val row = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(8), dp(6), dp(8), dp(6))
                    }
                    row.addView(TextView(activity).apply {
                        text = "$op\nmode: $mode"
                        setTextColor(Color.parseColor(if (isDark) "#F2F2F5" else "#0F172A"))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        typeface = Typeface.MONOSPACE
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    })
                    val targetMode = if (isAllowed) "ignore" else "allow"
                    val btn = makeAppActionButton(if (isAllowed) "Ignore" else "Allow", enabled = !protectedPkg, danger = isAllowed) {
                        val applyOp = {
                            if (OP_NAME_REGEX.matches(op)) {
                                appsExecutor.execute {
                                    val r = engine.executeShellV2("cmd appops set $quotedPkg $op $targetMode", timeoutMs = 10_000L)
                                    mainHandler.post {
                                        if (r.exitCode == 0) {
                                            Toast.makeText(activity, "$op -> $targetMode", Toast.LENGTH_SHORT).show()
                                            dialog.dismiss()
                                            showPermissionsAndAppOpsDialog(app)
                                        } else {
                                            Toast.makeText(activity, "AppOp change failed", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                }
                            }
                        }
                        if (isAllowed) {
                            showConfirmDialog("Restrict $op?", "Setting $op to ignore for ${app.label} may break background or media features.", "Restrict", danger = true, onConfirm = applyOp)
                        } else {
                            applyOp()
                        }
                    }
                    row.addView(btn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                    content.addView(row)
                }

                content.addView(makeDialogSectionHeader("Runtime Permissions (${runtimePerms.size})"))
                if (runtimePerms.isEmpty()) {
                    content.addView(makeDialogMutedText("No runtime permissions reported."))
                } else {
                    runtimePerms.take(40).forEach { (perm, granted) ->
                        val shortName = perm.substringAfterLast('.')
                        val row = LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(8), dp(6), dp(8), dp(6))
                        }
                        row.addView(TextView(activity).apply {
                            text = "$shortName\n${if (granted) "granted=true" else "granted=false"}"
                            setTextColor(Color.parseColor(if (isDark) "#F2F2F5" else "#0F172A"))
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                            typeface = Typeface.MONOSPACE
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        })
                        val btn = makeAppActionButton(if (granted) "Revoke" else "Grant", enabled = !protectedPkg, danger = granted) {
                            val action = {
                                if (PERM_NAME_REGEX.matches(perm)) {
                                    val sub = if (granted) "revoke" else "grant"
                                    val quotedPerm = LocalAdbEngine.shellSingleQuote(perm)
                                    appsExecutor.execute {
                                        val r = engine.executeShellV2("pm $sub $quotedPkg $quotedPerm", timeoutMs = 10_000L)
                                        mainHandler.post {
                                            if (r.exitCode == 0) {
                                                Toast.makeText(activity, "$shortName ${sub}d", Toast.LENGTH_SHORT).show()
                                                dialog.dismiss()
                                                showPermissionsAndAppOpsDialog(app)
                                            } else {
                                                Toast.makeText(activity, "Failed: ${r.stderr.take(80)}", Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                    }
                                }
                            }
                            if (granted) {
                                showConfirmDialog("Revoke $shortName?", "Revoking $perm from ${app.label} may stop features until re-granted.", "Revoke", danger = true, onConfirm = action)
                            } else {
                                action()
                            }
                        }
                        row.addView(btn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                        content.addView(row)
                    }
                }
            }
        }
    }

    private fun parseRuntimePermissions(dumpsys: String): List<Pair<String, Boolean>> {
        val result = linkedMapOf<String, Boolean>()
        var inRuntime = false
        for (rawLine in dumpsys.lineSequence()) {
            val line = rawLine.trim()
            if (line.startsWith("runtime permissions:")) {
                inRuntime = true
                continue
            }
            if (inRuntime && line.isEmpty()) break
            if (inRuntime && line.contains("granted=")) {
                val perm = line.substringBefore(':').trim()
                if (PERM_NAME_REGEX.matches(perm)) {
                    result[perm] = line.contains("granted=true")
                }
            }
        }
        return result.entries.map { it.key to it.value }
    }

    private fun parseAppOps(output: String, targets: List<String>): Map<String, String> {
        val map = mutableMapOf<String, String>()
        for (rawLine in output.lineSequence()) {
            val line = rawLine.trim()
            for (op in targets) {
                if (line.startsWith("$op:")) {
                    val mode = line.substringAfter(':').trim().substringBefore(' ').substringBefore(';').trim()
                    if (mode.isNotEmpty()) map[op] = mode
                }
            }
        }
        return map
    }

    // ---- Installer Inspection & Dual-Mode Streaming ----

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
        val isBundle = lower.endsWith(".apks") || lower.endsWith(".xapk") || lower.endsWith(".apkm") || lower.endsWith(".zip")
        val isApk = lower.endsWith(".apk")

        if (!isApk && !isBundle) {
            return PackagePreview(uri, displayName, fileSizeBytes, false, emptyList(), 0, 0L, false, 0, availableBytes, "Unsupported file type. Select .apk, .apks, .xapk, .apkm, or .zip.")
        }

        if (isApk) {
            val validZip = runCatching {
                activity.contentResolver.openInputStream(uri)?.use { hasZipMagicHeader(it) } ?: false
            }.getOrDefault(false)
            if (!validZip) {
                return PackagePreview(uri, displayName, fileSizeBytes, false, emptyList(), 0, 0L, false, 0, availableBytes, "File does not have a valid APK/ZIP header.")
            }
            return PackagePreview(uri, displayName, fileSizeBytes, false, listOf(displayName), 1, maxOf(0L, fileSizeBytes), fileSizeBytes < 0L, 0, availableBytes)
        }

        val apkNames = mutableListOf<String>()
        var obbCount = 0
        var totalDeclared = 0L
        var unknownSize = false
        var scanError: String? = null
        try {
            val raw = activity.contentResolver.openInputStream(uri) ?: throw IllegalStateException("Could not open selected archive.")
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
                                if (entry.size >= 0L) totalDeclared += entry.size else unknownSize = true
                            }
                            entryLower.endsWith(".obb") -> obbCount++
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
        } catch (t: Throwable) {
            scanError = "Could not inspect archive: ${t.message ?: t.javaClass.simpleName}"
        }
        if (scanError == null && apkNames.isEmpty()) scanError = "Archive contains zero .apk entries. Cannot install."
        return PackagePreview(uri, displayName, fileSizeBytes, true, apkNames.take(6), apkNames.size, totalDeclared, unknownSize, obbCount, availableBytes, scanError)
    }

    private fun renderPreview(preview: PackagePreview) {
        tvSelectedPkgName.text = preview.displayName
        val sizeStr = if (preview.fileSizeBytes >= 0L) formatBytes(preview.fileSizeBytes) else "unknown"
        val freeStr = formatBytes(preview.availableBytes)
        val kindStr = if (preview.isBundle) "Split bundle • ${preview.apkEntryCount} APK(s)" else "Single APK"
        val extraSize = if (preview.isBundle && preview.declaredUncompressedBytes > 0L) {
            " • est. ${formatBytes(preview.declaredUncompressedBytes)}" + (if (preview.hasUnknownEntrySizes) "+" else "")
        } else ""
        val splitsLine = if (preview.apkEntryNames.isNotEmpty() && preview.isBundle) {
            val suffix = if (preview.apkEntryCount > preview.apkEntryNames.size) " +${preview.apkEntryCount - preview.apkEntryNames.size} more" else ""
            "\nSplits: ${preview.apkEntryNames.joinToString(", ")}$suffix"
        } else ""
        tvSelectedPkgMeta.text = "$kindStr • $sizeStr$extraSize\nFree space: $freeStr$splitsLine"

        if (preview.obbEntryCount > 0) {
            tvObbWarning.visibility = View.VISIBLE
            tvObbWarning.text = if (isAdbConnected()) {
                "UID 2000 ready: ${preview.obbEntryCount} .obb expansion file(s) will be validated and copied to /storage/emulated/0/Android/obb/ after APK install."
            } else {
                "Scoped storage notice: Bundle includes ${preview.obbEntryCount} .obb expansion file(s). Connect Local ADB to auto-copy .obb assets; without ADB only APK split(s) install."
            }
        } else {
            tvObbWarning.visibility = View.GONE
        }

        when {
            preview.errorMessage != null -> setInstallStatus(preview.errorMessage, TONE_ERROR)
            preview.fileSizeBytes > 0L && preview.availableBytes > 0L && preview.fileSizeBytes * 2 > preview.availableBytes ->
                setInstallStatus("Warning: low free storage ($freeStr) for this package. Tap Install to try.", TONE_INFO)
            isAdbConnected() -> setInstallStatus("Ready for silent UID 2000 install of ${preview.apkEntryCount} APK file(s).", TONE_OK)
            else -> setInstallStatus("Ready to install ${preview.apkEntryCount} APK file(s).", TONE_OK)
        }
    }

    private fun startInstallSelectedPackage() {
        val preview = currentPreview ?: return
        if (preview.errorMessage != null || preview.apkEntryCount <= 0) {
            setInstallStatus(preview.errorMessage ?: "Select a valid APK or split bundle first.", TONE_ERROR)
            return
        }
        val useAdbSilent = isAdbConnected()
        if (!useAdbSilent && !canRequestPackageInstallsSafe()) {
            setInstallStatus("Enable 'Install unknown apps' first, or connect Wireless ADB for silent install.", TONE_ERROR)
            openUnknownAppsSettings()
            return
        }
        if (!isInstalling.compareAndSet(false, true)) return
        installCancelRequested.set(false)
        sessionCommitted.set(false)

        progressInstall.isIndeterminate = preview.fileSizeBytes <= 0L
        progressInstall.progress = 0
        progressInstall.visibility = View.VISIBLE
        setInstallStatus(if (useAdbSilent) "Creating UID 2000 pm install session…" else "Creating PackageInstaller session…", TONE_INFO)
        updateInstallActionStates()
        applyTheme(isDark)

        ioExecutor.execute {
            if (useAdbSilent) {
                streamPackageViaAdbSilent(preview)
            } else {
                streamPackageIntoInstaller(preview)
            }
        }
    }

    /**
     * Silent UID 2000 split-APK installer using binary-safe shell,v2,raw: streaming.
     * Pre-stages unknown-length entries in cacheDir/adb_stage/ to supply exact -S sizeBytes
     * to pm install-write, always deletes temp files in finally, and abandons on error/cancel.
     */
    private fun streamPackageViaAdbSilent(preview: PackagePreview) {
        val engine = localAdbEngine ?: run {
            finishAdbInstall(false, "Wireless ADB engine unavailable.")
            return
        }
        var adbSessionId = -1
        val stageDir = File(activity.cacheDir, "adb_stage").apply { mkdirs() }
        val stagedFiles = mutableListOf<File>()
        try {
            val createRes = engine.executeShellV2("pm install-create", timeoutMs = 15_000L, cancelledFlag = installCancelRequested)
            val sidMatch = Regex("""\[(\d+)\]""").find(createRes.stdout + " " + createRes.stderr)
            adbSessionId = sidMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: -1
            if (createRes.exitCode != 0 || adbSessionId <= 0) {
                throw IllegalStateException("pm install-create failed: ${createRes.stderr.ifBlank { createRes.stdout }.take(120)}")
            }
            activeAdbInstallSessionId.set(adbSessionId)

            val usedNames = HashSet<String>()
            var apkCount = 0
            var obbCount = 0
            var bytesSentTotal = 0L

            val openStream = activity.contentResolver.openInputStream(preview.uri)
                ?: throw IllegalStateException("Could not open selected document URI.")

            openStream.use { raw ->
                if (!preview.isBundle) {
                    val splitName = sanitizeApkEntryName(preview.displayName, usedNames)
                    val (exactSize, inputFile) = stageStreamToTempFile(raw, stageDir, "single_${System.nanoTime()}.apk")
                    stagedFiles.add(inputFile)
                    writeSplitViaAdbRaw(engine, adbSessionId, splitName, exactSize, inputFile, 1, 1) { sent ->
                        postInstallProgress(sent, exactSize, 1, 1)
                    }
                    bytesSentTotal += exactSize
                    apkCount = 1
                } else {
                    ZipInputStream(BufferedInputStream(raw, IO_BUFFER_BYTES)).use { zis ->
                        var entry = zis.nextEntry
                        while (entry != null) {
                            if (installCancelRequested.get() || isDetached.get()) throw InterruptedException("Install canceled")
                            if (!entry.isDirectory) {
                                val entryLower = entry.name.lowercase(Locale.ROOT)
                                if (entryLower.endsWith(".obb")) {
                                    obbCount++
                                } else if (entryLower.endsWith(".apk")) {
                                    val splitName = sanitizeApkEntryName(entry.name, usedNames)
                                    val (exactSize, tempFile) = stageStreamToTempFile(zis, stageDir, "split_${apkCount}_${System.nanoTime()}.apk")
                                    stagedFiles.add(tempFile)
                                    writeSplitViaAdbRaw(engine, adbSessionId, splitName, exactSize, tempFile, apkCount + 1, preview.apkEntryCount) { sent ->
                                        postInstallProgress(bytesSentTotal + sent, maxOf(preview.declaredUncompressedBytes, bytesSentTotal + exactSize), apkCount + 1, preview.apkEntryCount)
                                    }
                                    bytesSentTotal += exactSize
                                    apkCount++
                                    runCatching { tempFile.delete() }
                                }
                            }
                            zis.closeEntry()
                            entry = zis.nextEntry
                        }
                    }
                }
            }

            if (apkCount == 0) throw IllegalStateException("Archive contains zero .apk entries.")
            if (installCancelRequested.get() || isDetached.get()) throw InterruptedException("Install canceled")

            mainHandler.post {
                if (!isDetached.get()) {
                    progressInstall.isIndeterminate = true
                    setInstallStatus("Committing $apkCount APK(s) silently…", TONE_INFO)
                }
            }
            val commitRes = engine.executeShellV2("pm install-commit $adbSessionId", timeoutMs = 90_000L, cancelledFlag = installCancelRequested)
            val combined = (commitRes.stdout + " " + commitRes.stderr).trim()
            if (commitRes.exitCode != 0 || !combined.contains("Success", ignoreCase = true)) {
                throw IllegalStateException("pm install-commit failed: ${combined.ifBlank { "exit ${commitRes.exitCode}" }.take(140)}")
            }
            activeAdbInstallSessionId.set(-1)

            // Wave 2B: End-to-end .xapk + .obb sideloading via binary-safe shell,v2,raw:
            var obbCopied = 0
            var obbRejected = 0
            var obbFailed = 0
            if (preview.isBundle && obbCount > 0 && !installCancelRequested.get() && !isDetached.get()) {
                mainHandler.post {
                    if (!isDetached.get()) {
                        progressInstall.isIndeterminate = true
                        setInstallStatus("APKs installed — copying $obbCount .obb asset(s) via UID 2000…", TONE_INFO)
                    }
                }
                val obbStream = activity.contentResolver.openInputStream(preview.uri)
                if (obbStream != null) {
                    obbStream.use { rawObb ->
                        ZipInputStream(BufferedInputStream(rawObb, IO_BUFFER_BYTES)).use { zis ->
                            var entry = zis.nextEntry
                            while (entry != null) {
                                if (installCancelRequested.get() || isDetached.get()) break
                                if (!entry.isDirectory && entry.name.lowercase(Locale.ROOT).endsWith(".obb")) {
                                    val validated = LocalAdbEngine.validateXapkObbEntryPath(entry.name)
                                    if (validated == null) {
                                        obbRejected++
                                    } else {
                                        val ok = copyObbZipEntryViaAdbRaw(engine, zis, validated)
                                        if (ok) obbCopied++ else obbFailed++
                                    }
                                }
                                zis.closeEntry()
                                entry = zis.nextEntry
                            }
                        }
                    }
                } else {
                    obbFailed = obbCount
                }
            }

            val obbParts = mutableListOf<String>()
            if (obbCopied > 0) obbParts.add("$obbCopied OBB copied")
            if (obbRejected > 0) obbParts.add("$obbRejected invalid OBB rejected")
            if (obbFailed > 0) obbParts.add("$obbFailed OBB failed")
            val obbNote = if (obbParts.isNotEmpty()) " (${obbParts.joinToString(", ")})" else ""
            finishAdbInstall(true, "Silent UID 2000 install succeeded ($apkCount APK(s)$obbNote).")
        } catch (t: Throwable) {
            if (adbSessionId > 0) {
                runCatching { engine.executeShellV2("pm install-abandon $adbSessionId", timeoutMs = 8_000L) }
            }
            activeAdbInstallSessionId.set(-1)
            val canceled = t is InterruptedException || installCancelRequested.get()
            finishAdbInstall(false, if (canceled) "Silent install canceled & abandoned." else "Silent install error: ${t.message ?: t.javaClass.simpleName}", canceled = canceled)
        } finally {
            stagedFiles.forEach { f -> runCatching { if (f.exists()) f.delete() } }
            runCatching { stageDir.listFiles()?.forEach { f -> f.delete() } }
        }
    }

    private fun stageStreamToTempFile(stream: InputStream, stageDir: File, fileName: String): Pair<Long, File> {
        val avail = runCatching { StatFs(stageDir.path).availableBytes }.getOrDefault(Long.MAX_VALUE)
        if (avail < 32L * 1024L * 1024L) {
            throw IllegalStateException("Insufficient cache space to stage split APK.")
        }
        val target = File(stageDir, fileName)
        val buf = ByteArray(IO_BUFFER_BYTES)
        var total = 0L
        FileOutputStream(target).use { fos ->
            while (true) {
                if (installCancelRequested.get() || isDetached.get()) throw InterruptedException("Install canceled")
                val r = stream.read(buf)
                if (r <= 0) break
                fos.write(buf, 0, r)
                total += r
                if (total > MAX_STAGED_SPLIT_BYTES) {
                    throw IllegalStateException("Split APK exceeds safety limit.")
                }
            }
            fos.flush()
        }
        return total to target
    }

    private fun writeSplitViaAdbRaw(
        engine: LocalAdbEngine,
        sessionId: Int,
        splitName: String,
        exactBytes: Long,
        stagedFile: File,
        idx: Int,
        total: Int,
        onProgress: (Long) -> Unit
    ) {
        val safeQuotedName = LocalAdbEngine.shellSingleQuote(splitName)
        val cmd = "pm install-write -S $exactBytes $sessionId $safeQuotedName -"
        val errBuf = StringBuilder()
        var lastUiMs = 0L
        FileInputStream(stagedFile).use { fis ->
            val res = engine.executeShellV2Raw(
                command = cmd,
                stdinStream = fis,
                closeStdinWhenDone = true,
                onStderr = { bytes -> if (errBuf.length < 400) errBuf.append(String(bytes, Charsets.UTF_8)) },
                onStdinProgressBytes = { sent ->
                    val now = System.currentTimeMillis()
                    if (now - lastUiMs >= 120L) {
                        lastUiMs = now
                        onProgress(sent)
                    }
                },
                timeoutMs = 120_000L,
                cancelledFlag = installCancelRequested
            )
            if (res.cancelled) throw InterruptedException("Install canceled")
            if (res.timedOut) throw IllegalStateException("Timed out streaming split $idx/$total")
            if (res.exitCode != 0 || res.errorMessage != null) {
                throw IllegalStateException("pm install-write failed for $splitName: ${errBuf.toString().ifBlank { res.errorMessage ?: "exit ${res.exitCode}" }}")
            }
        }
    }

    /**
     * Streams a single validated .obb ZipInputStream entry directly into
     * /storage/emulated/0/Android/obb/<pkg>/<file>.obb using binary-safe shell,v2,raw:.
     * Removes partial files via rm -f on cancel, timeout, or non-zero exit code.
     */
    private fun copyObbZipEntryViaAdbRaw(
        engine: LocalAdbEngine,
        zis: ZipInputStream,
        target: LocalAdbEngine.ValidatedObbTarget
    ): Boolean {
        val safeDest = LocalAdbEngine.confineAndroidDataOrObbPath(target.remotePath) ?: return false
        if (LocalAdbEngine.isAndroidDataOrObbRoot(safeDest)) return false
        val parentDir = safeDest.substringBeforeLast('/')
        val mkRes = engine.executeShellV2(
            command = "mkdir -p ${LocalAdbEngine.shellSingleQuote(parentDir)}",
            timeoutMs = 15_000L,
            cancelledFlag = installCancelRequested
        )
        if (mkRes.exitCode != 0) return false

        val quotedDest = LocalAdbEngine.shellSingleQuote(safeDest)
        var lastUiMs = 0L
        val nonClosingEntryStream = object : InputStream() {
            override fun read(): Int = zis.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = zis.read(b, off, len)
        }
        val res = engine.executeShellV2Raw(
            command = "cat > $quotedDest",
            stdinStream = nonClosingEntryStream,
            closeStdinWhenDone = true,
            onStdinProgressBytes = { sent ->
                val now = System.currentTimeMillis()
                if (now - lastUiMs >= 120L) {
                    lastUiMs = now
                    mainHandler.post {
                        if (!isDetached.get()) {
                            setInstallStatus("Copying OBB ${target.fileName} (${formatBytes(sent)})…", TONE_INFO)
                        }
                    }
                }
            },
            timeoutMs = 300_000L,
            cancelledFlag = installCancelRequested
        )
        val failed = res.cancelled || res.timedOut || res.errorMessage != null || res.exitCode != 0
        if (failed) {
            runCatching { engine.executeShellV2("rm -f $quotedDest", timeoutMs = 8_000L) }
            return false
        }
        return true
    }

    private fun finishAdbInstall(ok: Boolean, message: String, canceled: Boolean = false) {
        isInstalling.set(false)
        sessionCommitted.set(false)
        mainHandler.post {
            if (isDetached.get()) return@post
            progressInstall.visibility = View.GONE
            setInstallStatus(message, if (ok) TONE_OK else if (canceled) TONE_MUTED else TONE_ERROR)
            if (ok) Toast.makeText(activity, "Silent install complete", Toast.LENGTH_SHORT).show()
            updateInstallActionStates()
            applyTheme(isDark)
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
                    session.openWrite(splitName, 0L, -1L).use { out ->
                        while (true) {
                            if (installCancelRequested.get() || isDetached.get()) throw InterruptedException("Install canceled")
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
                            if (installCancelRequested.get() || isDetached.get()) throw InterruptedException("Install canceled")
                            if (!entry.isDirectory) {
                                val entryLower = entry.name.lowercase(Locale.ROOT)
                                if (entryLower.endsWith(".obb")) {
                                    obbCount++
                                } else if (entryLower.endsWith(".apk")) {
                                    val splitName = sanitizeApkEntryName(entry.name, usedNames)
                                    session.openWrite(splitName, 0L, -1L).use { out ->
                                        while (true) {
                                            if (installCancelRequested.get() || isDetached.get()) throw InterruptedException("Install canceled")
                                            val read = zis.read(buffer)
                                            if (read <= 0) break
                                            out.write(buffer, 0, read)
                                            bytesWrittenTotal += read
                                            val now = System.currentTimeMillis()
                                            if (now - lastUiUpdateMs >= 120L) {
                                                lastUiUpdateMs = now
                                                postInstallProgress(bytesWrittenTotal, maxOf(preview.declaredUncompressedBytes, preview.fileSizeBytes), apkCount + 1, preview.apkEntryCount)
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

            if (apkCount == 0) throw IllegalStateException("Archive contains zero .apk entries. Session abandoned.")
            if (installCancelRequested.get() || isDetached.get()) throw InterruptedException("Install canceled")

            val callbackIntent = Intent(activity.applicationContext, PackageInstallStatusReceiver::class.java)
            val pendingFlags = PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            val pendingIntent = PendingIntent.getBroadcast(activity.applicationContext, sessionId, callbackIntent, pendingFlags)

            sessionCommitted.set(true)
            session.commit(pendingIntent.intentSender)
            runCatching { session.close() }
            session = null

            val obbNote = if (obbCount > 0) " ($obbCount .obb skipped due to scoped storage)" else ""
            mainHandler.post {
                if (isDetached.get()) return@post
                progressInstall.isIndeterminate = true
                setInstallStatus("Committed $apkCount APK(s)$obbNote — waiting for system prompt…", TONE_INFO)
            }
        } catch (t: Throwable) {
            runCatching { session?.close() }
            if (sessionId != -1) runCatching { packageInstaller.abandonSession(sessionId) }
            activeSessionId.set(-1)
            sessionCommitted.set(false)
            isInstalling.set(false)
            val canceled = t is InterruptedException || installCancelRequested.get()
            val msg = if (canceled) "Installation canceled and session abandoned." else "Install error: ${t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName}"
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
        val adbSid = activeAdbInstallSessionId.getAndSet(-1)
        if (adbSid > 0) {
            shellExecutor.execute {
                runCatching { localAdbEngine?.executeShellV2("pm install-abandon $adbSid", timeoutMs = 8_000L) }
            }
        }
        activeSessionId.set(-1)
        sessionCommitted.set(false)
        isInstalling.set(false)
        progressInstall.visibility = View.GONE
        setInstallStatus("Installation canceled.", TONE_MUTED)
        updateInstallActionStates()
        applyTheme(isDark)
    }

    // ---- Dual-Mode Shell (UID 2000 or Sandbox sh fallback) ----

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
        val useAdb = isAdbConnected()
        shellStopRequested.set(false)
        shellTimedOut.set(false)
        adbShellCancelFlag.set(false)
        shellTailBuffer.clear()
        lastShellStatusText = if (useAdb) "Running (UID 2000): $command" else "Running (sandbox): $command"
        tvShellMeta.text = lastShellStatusText
        tvShellOutput.text = if (useAdb) "Executing over Wireless ADB (UID 2000)…" else "Executing in ${activity.filesDir.absolutePath}…"
        updateShellActionStates()
        applyTheme(isDark)

        shellExecutor.execute {
            val startedMs = System.currentTimeMillis()
            var exitCode = -1
            var launchError: String? = null

            if (useAdb) {
                val engine = localAdbEngine
                if (engine == null || !engine.isConnected()) {
                    launchError = "Wireless ADB disconnected."
                } else {
                    val res = engine.executeShellV2(
                        command = command,
                        timeoutMs = SHELL_TIMEOUT_MS,
                        cancelledFlag = adbShellCancelFlag,
                        maxOutputBytes = MAX_SHELL_OUTPUT_BYTES
                    )
                    val combined = buildString {
                        if (res.stdout.isNotEmpty()) append(res.stdout)
                        if (res.stderr.isNotEmpty()) {
                            if (isNotEmpty()) append("\n")
                            append("[stderr]\n").append(res.stderr)
                        }
                    }.toByteArray(Charsets.UTF_8)
                    shellTailBuffer.append(combined, 0, combined.size)
                    exitCode = res.exitCode
                    if (res.timedOut) shellTimedOut.set(true)
                    if (res.cancelled) shellStopRequested.set(true)
                    launchError = res.errorMessage
                }
                isShellRunning.set(false)
            } else {
                var proc: Process? = null
                try {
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
            }

            val elapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
            val body = formatShellSnapshot(shellTailBuffer)
            val finalOutput = when {
                launchError != null -> "Error: $launchError"
                body.isNotEmpty() -> body
                else -> "(no output)"
            }
            val modeTag = if (useAdb) "UID 2000" else "sandbox"
            val statusBadge = when {
                shellTimedOut.get() -> "Timed out after 20s"
                shellStopRequested.get() -> "Stopped by user"
                launchError != null -> "Failed"
                else -> "Exit $exitCode"
            }
            val truncSuffix = if (shellTailBuffer.wasTruncated) " • tail 256 KB" else ""
            val meta = "$statusBadge ($modeTag) • ${elapsedMs} ms • ${formatBytes(shellTailBuffer.totalBytesSeen)}$truncSuffix"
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
        adbShellCancelFlag.set(true)
        runCatching { activeWatchdog?.cancel(true) }
        activeWatchdog = null
        val proc = activeProcess
        if (proc != null) {
            runCatching { proc.destroyForcibly() }
        }
        if (userInitiated) {
            mainHandler.post {
                if (!isDetached.get()) tvShellMeta.text = "Stopping…"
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
        lastShellStatusText = if (isAdbConnected()) "Idle • UID 2000" else "Idle • sandbox working dir: app files"
        tvShellMeta.text = lastShellStatusText
        tvShellOutput.text = "Output appears here."
    }

    private fun formatShellSnapshot(tail: TailByteBuffer): String {
        val body = tail.snapshotUtf8()
        return if (tail.wasTruncated) "[...output truncated to last 256 KB...]\n$body" else body
    }

    private fun updateInstallPermissionUi() {
        val granted = canRequestPackageInstallsSafe() || isAdbConnected()
        tvInstallPermBadge.text = when {
            isAdbConnected() -> "Silent UID 2000 install: READY"
            granted -> "Install unknown apps: ALLOWED"
            else -> "Install unknown apps: REQUIRED"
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

    private fun canRequestPackageInstallsSafe(): Boolean =
        runCatching { activity.packageManager.canRequestPackageInstalls() }.getOrDefault(true)

    private fun openUnknownAppsSettings() {
        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}"))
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

    private fun queryAvailableBytes(): Long =
        runCatching { StatFs(activity.filesDir.path).availableBytes }.getOrDefault(0L)

    private fun formatBytes(bytes: Long): String {
        val b = bytes.coerceAtLeast(0L)
        return when {
            b >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f GB", b / (1024.0 * 1024.0 * 1024.0))
            b >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", b / (1024.0 * 1024.0))
            b >= 1024L -> String.format(Locale.US, "%.1f KB", b / 1024.0)
            else -> "$b B"
        }
    }

    // ---- Dialog Helpers (all tracked in activeDialogs) ----

    private fun createThemedDialog(title: String): Dialog {
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
            background = makeRoundedBg(if (isDark) "#0E0E12" else "#FFFFFF", if (isDark) "#1E1E26" else "#E2E8F0", 18f)
        }
        root.addView(TextView(activity).apply {
            text = title
            setTextColor(Color.parseColor(if (isDark) "#F2F2F5" else "#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, dp(10))
        })
        val body = LinearLayout(activity).apply {
            id = DIALOG_BODY_ID
            orientation = LinearLayout.VERTICAL
        }
        root.addView(body, matchWrap())
        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout((activity.resources.displayMetrics.widthPixels * 0.92f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        return dialog
    }

    private fun showConfirmDialog(title: String, message: String, confirmLabel: String, danger: Boolean, onConfirm: () -> Unit) {
        val dialog = createThemedDialog(title)
        val body = dialog.findViewById<LinearLayout>(DIALOG_BODY_ID)
        body.addView(makeDialogMutedText(message), matchWrap(bottom = dp(14)))
        val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val btnCancel = makeDialogButton("Cancel", primary = false) { dialog.dismiss() }
        val btnYes = makeDialogButton(confirmLabel, primary = true, danger = danger) {
            dialog.dismiss()
            onConfirm()
        }
        row.addView(btnCancel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        row.addView(btnYes, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        body.addView(row, matchWrap())
        showTrackedDialog(dialog)
    }

    private fun showTrackedDialog(dialog: Dialog) {
        activeDialogs.add(dialog)
        dialog.setOnDismissListener { activeDialogs.remove(dialog) }
        runCatching { dialog.show() }
    }

    private fun makeDialogMutedText(text: String): TextView = TextView(activity).apply {
        this.text = text
        setTextColor(Color.parseColor(if (isDark) "#A1A1AA" else "#475569"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
    }

    private fun makeDialogSectionHeader(text: String): TextView = TextView(activity).apply {
        this.text = text
        setTextColor(Color.parseColor(if (isDark) "#00E5FF" else "#0284C7"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setTypeface(null, Typeface.BOLD)
        setPadding(0, dp(10), 0, dp(4))
    }

    private fun makeDialogInput(hint: String, initial: String, type: Int): EditText = EditText(activity).apply {
        this.hint = hint
        setText(initial)
        inputType = type
        typeface = Typeface.MONOSPACE
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        minHeight = dp(48)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = makeRoundedBg(if (isDark) "#121217" else "#F8FAFC", if (isDark) "#262D40" else "#CBD5E1", 10f)
        setTextColor(Color.parseColor(if (isDark) "#F2F2F5" else "#0F172A"))
        setHintTextColor(Color.parseColor(if (isDark) "#8A8A98" else "#64748B"))
    }

    private fun makeDialogButton(label: String, primary: Boolean, danger: Boolean = false, onClick: () -> Unit): Button =
        Button(activity).apply {
            isAllCaps = false
            text = label
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(null, Typeface.BOLD)
            val fill = when {
                danger -> "#B91C1C"
                primary -> "#2563EB"
                isDark -> "#16161D"
                else -> "#F1F5F9"
            }
            val stroke = when {
                danger -> "#EF4444"
                primary -> "#3B82F6"
                isDark -> "#262D40"
                else -> "#CBD5E1"
            }
            background = makeRoundedBg(fill, stroke, 10f)
            setTextColor(if (primary || danger) Color.WHITE else Color.parseColor(if (isDark) "#F2F2F5" else "#0F172A"))
            setOnClickListener { onClick() }
        }

    private fun makeAppActionButton(label: String, enabled: Boolean, danger: Boolean, onClick: () -> Unit): Button =
        Button(activity).apply {
            isAllCaps = false
            text = label
            isEnabled = enabled
            minWidth = 0
            minHeight = dp(48)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            val fill = when {
                !enabled -> if (isDark) "#111116" else "#E2E8F0"
                danger -> if (isDark) "#1E1618" else "#FEE2E2"
                isDark -> "#121217"
                else -> "#FFFFFF"
            }
            val stroke = when {
                !enabled -> if (isDark) "#1E1E26" else "#CBD5E1"
                danger -> if (isDark) "#4C1D24" else "#FCA5A5"
                isDark -> "#262D40"
                else -> "#CBD5E1"
            }
            val txt = when {
                !enabled -> if (isDark) "#52525B" else "#94A3B8"
                danger -> if (isDark) "#FCA5A5" else "#991B1B"
                isDark -> "#E2E8F0"
                else -> "#0F172A"
            }
            background = makeRoundedBg(fill, stroke, 10f)
            setTextColor(Color.parseColor(txt))
            setOnClickListener { onClick() }
        }

    private fun createCard(topMargin: Int = 0): LinearLayout {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        card.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            this.topMargin = topMargin
        }
        themedCards.add(card)
        return card
    }

    private fun matchWrap(top: Int = 0, bottom: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = top
            bottomMargin = bottom
        }

    private fun makeRoundedBg(fillHex: String, strokeHex: String, radiusDp: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * activity.resources.displayMetrics.density
            setColor(Color.parseColor(fillHex))
            setStroke(dp(1), Color.parseColor(strokeHex))
        }

    private fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).toInt().coerceAtLeast(1)

    companion object {
        private const val DIALOG_BODY_ID = 0x5F01A2B3
        private const val MODE_APPS = 0
        private const val MODE_INSTALLER = 1
        private const val MODE_SHELL = 2

        private const val FILTER_USER = 0
        private const val FILTER_SYSTEM = 1
        private const val FILTER_FROZEN = 2

        private const val IO_BUFFER_BYTES = 64 * 1024
        private const val MAX_INSPECT_ENTRIES = 512
        private const val MAX_STAGED_SPLIT_BYTES = 1024L * 1024L * 1024L
        internal const val MAX_SHELL_OUTPUT_BYTES = 256 * 1024
        private const val SHELL_TIMEOUT_MS = 20_000L

        private const val TONE_MUTED = 0
        private const val TONE_INFO = 1
        private const val TONE_OK = 2
        private const val TONE_ERROR = 3

        private val PERM_NAME_REGEX = Regex("^[a-zA-Z0-9._]+$")
        private val OP_NAME_REGEX = Regex("^[A-Z0-9_]+$")
    }
}
