package com.example.floatingvolume

import android.app.Activity
import com.example.floatingvolume.ui.theme.FerriteThemeTokens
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
import android.content.pm.PackageManager
import android.graphics.Color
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
import android.os.SystemClock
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
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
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
        val isProtected: Boolean,
        val sensitivePermCount: Int = 0,
        val lastUpdateTimeMs: Long = 0L,
        val estimatedSizeKb: Long = 0L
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
    private var transportClient: DaemonTransportClient? = null
    private var cacheCleanerController: CacheCleanerController? = null
    private var termuxBridge: TermuxHttpBridge? = null
    private var pairingStatusReceiver: BroadcastReceiver? = null
    private var daemonAutoStartInFlight = AtomicBoolean(false)
    private var discoveredConnectPort: Int = 0
    private var lastUptimeTickRunnable: Runnable? = null

    private val dpiRevertPending = AtomicBoolean(false)
    private var dpiPriorOverride: Int? = null
    private var dpiRevertRunnable: Runnable? = null
    private var dpiCountdownDialog: Dialog? = null
    private val isExtractingApk = AtomicBoolean(false)
    private var activeAnimScale: String = "1"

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

    private var activeMode: Int = SEC_SHELL
    private val sectionExpanded = booleanArrayOf(true, false, false, false, false)
    private var activeAppFilter: Int = FILTER_USER
    private var isAppsLoading: Boolean = false
    private var loadedApps: List<AppEntry> = emptyList()
    private var appSearchQuery: String = ""
    private val selectedBatchPackages = LinkedHashSet<String>()
    private var shellSearchQuery: String = ""
    private var shellLevelFilter: String = "ALL"
    private var shellFontSp: Float = 11.5f
    private var shellRawOutputFull: String = ""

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
    private val accordionCards = mutableListOf<LinearLayout>()
    private val accordionHeaders = mutableListOf<LinearLayout>()
    private val accordionBodies = mutableListOf<LinearLayout>()
    private val accordionChevrons = mutableListOf<TextView>()
    private val accordionTitles = mutableListOf<TextView>()
    private val accordionBadges = mutableListOf<TextView>()
    private val accordionDividers = mutableListOf<View>()
    private val appFilterButtons = mutableListOf<Button>()
    private var uiBuilt = false

    // Compact Live Status Hero UI
    private lateinit var viewAdbStatusDot: View
    private lateinit var tvAdbModeTitle: TextView
    private lateinit var tvAdbStatusBadge: TextView
    private lateinit var tvAdbStatusSub: TextView
    private lateinit var btnDaemonStart: Button
    private lateinit var btnDaemonRestart: Button
    private lateinit var btnDaemonStop: Button
    private lateinit var btnAdbPair: Button

    // Always-visible Top-Level Banners (never collapsed)
    private lateinit var apiWarningCard: LinearLayout
    private lateinit var tvApiWarningText: TextView
    private lateinit var rebootCard: LinearLayout
    private lateinit var tvRebootHint: TextView
    private lateinit var btnRebootStep1: Button
    private lateinit var btnRebootStep2: Button

    // Section 5: Connection & Detached Daemon Settings UI
    private lateinit var tvHeroPid: TextView
    private lateinit var tvHeroUptime: TextView
    private lateinit var tvHeroPort: TextView
    private lateinit var switchDetachedMode: Switch
    private lateinit var btnAdbPairDetail: Button
    private lateinit var btnAdbManualPair: Button
    private lateinit var btnAdbConnectToggle: Button
    private lateinit var btnAdbManualConnect: Button
    private lateinit var btnAdbUnpair: Button
    private lateinit var tvConnDiagSummary: TextView

    // 5 Accordion Body Containers
    private lateinit var shellCardContainer: LinearLayout
    private lateinit var appsCardContainer: LinearLayout
    private lateinit var installerCardContainer: LinearLayout
    private lateinit var tweaksCardContainer: LinearLayout
    private lateinit var brokerCardContainer: LinearLayout
    private lateinit var connectionCardContainer: LinearLayout
    private lateinit var shellOutputHScroll: HorizontalScrollView
    private lateinit var btnPreviewTermuxScript: Button

    // Broker / Termux / Audit UI
    private lateinit var tvBrokerAuthority: TextView
    private lateinit var btnRefreshAuthorized: Button
    private lateinit var btnRevokeAllClients: Button
    private lateinit var authorizedAppsContainer: LinearLayout
    private lateinit var switchTermuxBridge: Switch
    private lateinit var tvTermuxStatus: TextView
    private lateinit var btnCopyTermuxScript: Button
    private lateinit var btnSaveTermuxScript: Button
    private lateinit var btnRotateTermuxToken: Button
    private lateinit var btnStopTermuxBridge: Button
    private lateinit var btnRefreshAudit: Button
    private lateinit var btnClearAudit: Button
    private lateinit var auditLogContainer: LinearLayout

    // Power Tweaks UI
    private lateinit var btnTweaksCacheCleaner: Button
    private lateinit var tvPhantomStatus: TextView
    private lateinit var btnPhantomDisable: Button
    private lateinit var btnPhantomRestore: Button
    private lateinit var tvExtractStatus: TextView
    private lateinit var btnExtractApk: Button
    private lateinit var animScaleScroll: HorizontalScrollView
    private val animScaleButtons = mutableListOf<Button>()
    private lateinit var tvAnimStatus: TextView
    private lateinit var etDpiInput: EditText
    private lateinit var btnApplyDpi: Button
    private lateinit var btnResetDpi: Button
    private lateinit var tvDpiStatus: TextView

    // Apps Manager UI
    private lateinit var appFilterScroll: HorizontalScrollView
    private lateinit var etAppSearch: EditText
    private lateinit var btnRefreshApps: Button
    private lateinit var tvAppsSummary: TextView
    private lateinit var batchAppsRow: LinearLayout
    private lateinit var btnBatchFreeze: Button
    private lateinit var btnBatchStop: Button
    private lateinit var btnBatchClearSel: Button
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
    private lateinit var btnSaveShellLog: Button
    private lateinit var etShellSearch: EditText
    private val shellLevelButtons = mutableListOf<Button>()
    private lateinit var btnShellZoomOut: Button
    private lateinit var btnShellZoomIn: Button
    private lateinit var tvShellMeta: TextView
    private lateinit var scrollShellOutput: ScrollView
    private lateinit var tvShellOutput: TextView
    private val recentShellCommands = mutableListOf<String>()
    private var recentShellScroll: HorizontalScrollView? = null
    private var recentShellRow: LinearLayout? = null
    private var lastReadinessJson: String = ""

    fun attach() {
        if (AppLockManager.isDuressSessionActive()) {
            hostContainer.removeAllViews()
            return
        }
        isDetached.set(false)
        PackageInstallStatusReceiver.setListener(this)
        if (localAdbEngine == null) {
            localAdbEngine = LocalAdbEngine(activity.applicationContext, prefs)
        }
        if (transportClient == null) {
            transportClient = DaemonTransportClient(activity.applicationContext, prefs) { localAdbEngine }
        }
        registerPairingStatusReceiver()
        loadAccordionPrefs()
        isDark = isDarkThemeProvider()
        if (!uiBuilt) {
            buildUi()
            uiBuilt = true
        }
        applyTheme(isDark)
        refresh()
        probeDetachedDaemonState()
        startUptimeTicker()
    }

    fun refresh() {
        if (AppLockManager.isDuressSessionActive()) {
            hostContainer.removeAllViews()
            return
        }
        if (!uiBuilt || isDetached.get()) return
        updateAdbHeaderUi()
        updateAccordionVisibility()
        updateAccordionBadges()
        rebuildShellPresets()
        updateInstallPermissionUi()
        updateInstallActionStates()
        updateShellActionStates()
        applyTheme(isDark)
    }

    fun openCacheCleanerSheet() {
        if (isDetached.get() || activity.isFinishing || activity.isDestroyed) return
        if (localAdbEngine == null) {
            localAdbEngine = LocalAdbEngine(activity.applicationContext, prefs)
        }
        if (transportClient == null) {
            transportClient = DaemonTransportClient(activity.applicationContext, prefs) { localAdbEngine }
        }
        if (uiBuilt) {
            expandAndScrollToSection(SEC_TWEAKS)
        }
        val cleaner = cacheCleanerController ?: CacheCleanerController(
            activity = activity,
            prefs = prefs,
            isDarkThemeProvider = isDarkThemeProvider,
            transportClientProvider = { transportClient },
            registerDialog = { d -> activeDialogs.add(d) },
            unregisterDialog = { d -> activeDialogs.remove(d) }
        ).also { cacheCleanerController = it }
        cleaner.showSheet()
    }

    fun isPointInsideInteractiveHorizontal(rawX: Float, rawY: Float): Boolean {
        if (!uiBuilt) return false
        val candidates = listOf<View>(appFilterScroll, presetScrollView, animScaleScroll, shellOutputHScroll)
        return candidates.any { v -> v.isShown && isPointInsideView(v, rawX, rawY) }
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

        themedDividersApply(dark)

        appFilterButtons.forEachIndexed { idx, btn ->
            val active = idx == activeAppFilter
            btn.background = makeRoundedBg(
                if (active) (if (dark) "#0C4A6E" else "#0284C7") else if (dark) "#121217" else "#F8FAFC",
                if (active) "#0EA5E9" else if (dark) "#262D40" else "#CBD5E1",
                10f
            )
            btn.setTextColor(if (active) Color.WHITE else textMuted)
        }

        val daemonActive = transportClient?.isDaemonAlive() == true
        btnDaemonStart.background = makeRoundedBg(
            if (!daemonActive && isAdbSupported() && isAdbPaired()) "#059669" else if (dark) "#1A2220" else "#E2E8F0",
            if (!daemonActive && isAdbSupported() && isAdbPaired()) "#10B981" else if (dark) "#263330" else "#CBD5E1",
            10f
        )
        btnDaemonStart.setTextColor(if (!daemonActive && isAdbSupported() && isAdbPaired()) Color.WHITE else textMuted)
        btnDaemonRestart.background = makeRoundedBg(
            if (connected) "#2563EB" else if (dark) "#16161D" else "#F1F5F9",
            if (connected) "#3B82F6" else if (dark) "#262D40" else "#CBD5E1",
            10f
        )
        btnDaemonRestart.setTextColor(if (connected) Color.WHITE else textMuted)
        btnDaemonStop.background = makeRoundedBg(
            if (connected) "#991B1B" else if (dark) "#1E1618" else "#FEE2E2",
            if (connected) "#EF4444" else if (dark) "#3A2226" else "#FCA5A5",
            10f
        )
        btnDaemonStop.setTextColor(if (connected) Color.WHITE else Color.parseColor(if (dark) "#FCA5A5" else "#991B1B"))

        btnRebootStep1.background = makeRoundedBg("#D97706", "#F59E0B", 10f)
        btnRebootStep1.setTextColor(Color.WHITE)
        btnRebootStep2.background = makeRoundedBg("#059669", "#10B981", 10f)
        btnRebootStep2.setTextColor(Color.WHITE)

        val apiWarnBg = if (dark) "#231B12" else "#FEF3C7"
        val apiWarnStroke = "#F59E0B"
        val apiWarnTxt = Color.parseColor(if (dark) "#FCD34D" else "#92400E")
        run {
            val pL = apiWarningCard.paddingLeft; val pT = apiWarningCard.paddingTop
            val pR = apiWarningCard.paddingRight; val pB = apiWarningCard.paddingBottom
            apiWarningCard.background = makeRoundedBg(apiWarnBg, apiWarnStroke, 14f)
            apiWarningCard.setPadding(pL, pT, pR, pB)
            tvApiWarningText.setTextColor(apiWarnTxt)
        }

        btnAdbPair.background = makeRoundedBg(
            if (isAdbSupported() && localAdbEngine?.isConnected() != true) "#2563EB" else if (dark) "#16161D" else "#F1F5F9",
            if (isAdbSupported() && localAdbEngine?.isConnected() != true) "#3B82F6" else if (dark) "#262D40" else "#CBD5E1",
            10f
        )
        btnAdbPair.setTextColor(if (isAdbSupported() && localAdbEngine?.isConnected() != true) Color.WHITE else textMuted)

        btnAdbPairDetail.background = makeRoundedBg("#2563EB", "#3B82F6", 10f)
        btnAdbPairDetail.setTextColor(Color.WHITE)

        btnAdbConnectToggle.background = makeRoundedBg(
            if (localAdbEngine?.isConnected() == true) "#991B1B" else "#059669",
            if (localAdbEngine?.isConnected() == true) "#EF4444" else "#10B981",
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

        btnTweaksCacheCleaner.background = makeRoundedBg("#2563EB", "#3B82F6", 10f)
        btnTweaksCacheCleaner.setTextColor(Color.WHITE)

        btnPhantomDisable.background = makeRoundedBg(
            if (connected) "#059669" else if (dark) "#1A2220" else "#E2E8F0",
            if (connected) "#10B981" else if (dark) "#263330" else "#CBD5E1",
            10f
        )
        btnPhantomDisable.setTextColor(if (connected) Color.WHITE else textMuted)

        btnExtractApk.background = makeRoundedBg(
            if (connected) "#2563EB" else if (dark) "#16161D" else "#F1F5F9",
            if (connected) "#3B82F6" else if (dark) "#262D40" else "#CBD5E1",
            10f
        )
        btnExtractApk.setTextColor(if (connected) Color.WHITE else textMuted)

        animScaleButtons.forEach { btn ->
            val scaleVal = btn.tag as? String ?: ""
            val active = scaleVal == activeAnimScale
            btn.background = makeRoundedBg(
                if (active) "#2563EB" else if (dark) "#121217" else "#F8FAFC",
                if (active) "#3B82F6" else if (dark) "#262D40" else "#CBD5E1",
                10f
            )
            btn.setTextColor(if (active) Color.WHITE else textMuted)
        }

        etDpiInput.background = makeRoundedBg(inputBg, inputStroke, 10f)
        etDpiInput.setTextColor(textPrimary)
        etDpiInput.setHintTextColor(textMuted)

        btnApplyDpi.background = makeRoundedBg(
            if (connected) "#D97706" else if (dark) "#231B12" else "#FEF3C7",
            "#F59E0B",
            10f
        )
        btnApplyDpi.setTextColor(if (connected) Color.WHITE else Color.parseColor(if (dark) "#FCD34D" else "#92400E"))

        applyAccordionThemes(dark, cardBg, cardStroke, textPrimary, textMuted, accentText)
        applyInstallStatusTone(lastInstallTone)
        updateAdbStatusBadgeColor()
        updateInstallPermissionUi()
        refreshBrokerSection()
        updateAccordionBadges()
    }

    private fun themedDividersApply(dark: Boolean) {
        val divColor = Color.parseColor(if (dark) "#1E1E26" else "#E2E8F0")
        accordionDividers.forEach { it.setBackgroundColor(divColor) }
    }

    private fun applyAccordionThemes(
        dark: Boolean,
        cardBg: String,
        cardStroke: String,
        textPrimary: Int,
        textMuted: Int,
        accentText: Int
    ) {
        val badgeBg = if (dark) "#16161D" else "#F1F5F9"
        val badgeStroke = if (dark) "#262D40" else "#CBD5E1"
        accordionCards.forEachIndexed { idx, card ->
            val pL = card.paddingLeft; val pT = card.paddingTop; val pR = card.paddingRight; val pB = card.paddingBottom
            val expanded = sectionExpanded.getOrElse(idx) { false }
            val stroke = if (expanded) (if (dark) "#2D3748" else "#94A3B8") else cardStroke
            card.background = makeRoundedBg(cardBg, stroke, 14f)
            card.setPadding(pL, pT, pR, pB)
        }
        accordionChevrons.forEach { it.setTextColor(accentText) }
        accordionTitles.forEach { it.setTextColor(textPrimary) }
        accordionBadges.forEachIndexed { idx, badge ->
            val txt = badge.text?.toString().orEmpty()
            val highlight = txt.contains("UID 2000") || txt.contains("ON") || txt == "Paired"
            if (highlight) {
                badge.background = makeRoundedBg(
                    if (dark) "#0F2922" else "#DCFCE7",
                    "#10B981",
                    99f
                )
                badge.setTextColor(Color.parseColor(if (dark) "#6EE7B7" else "#065F46"))
            } else {
                badge.background = makeRoundedBg(badgeBg, badgeStroke, 99f)
                badge.setTextColor(textMuted)
            }
        }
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
        activeMode = SEC_APPS
        expandAndScrollToSection(SEC_APPS)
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
                transportClient?.executeShellV2("pm install-abandon $pendingAdbSid", timeoutMs = 4_000L)
            }
        }

        stopUptimeTicker()
        cancelAndRevertPendingDpiIfNeeded()
        runCatching { termuxBridge?.shutdown() }
        termuxBridge = null
        runCatching { cacheCleanerController?.detach() }
        cacheCleanerController = null
        activeDialogs.forEach { d -> runCatching { if (d.isShowing) d.dismiss() } }
        activeDialogs.clear()
        runCatching { activeWatchdog?.cancel(true) }
        // Intentionally do NOT stop an active detached daemon on Activity destroy — only Stop kills it.
        runCatching { transportClient?.detach() }
        transportClient = null
        runCatching { localAdbEngine?.shutdown() }
        localAdbEngine = null
        runCatching { ioExecutor.shutdownNow() }
        runCatching { shellExecutor.shutdownNow() }
        runCatching { appsExecutor.shutdownNow() }
        runCatching { watchdogExecutor.shutdownNow() }
    }

    fun getLocalAdbEngine(): LocalAdbEngine? = localAdbEngine
    fun getTransportClient(): DaemonTransportClient? = transportClient

    private fun isAdbConnected(): Boolean =
        transportClient?.isConnected() == true || localAdbEngine?.isConnected() == true
    private fun isAdbSupported(): Boolean = localAdbEngine?.isPlatformSupported() == true
    private fun isAdbPaired(): Boolean = localAdbEngine?.hasPairedIdentity() == true

    private fun probeDetachedDaemonState() {
        val client = transportClient ?: return
        client.probeSessionOnStartup { status ->
            mainHandler.post {
                if (isDetached.get()) return@post
                if (status.mode == DaemonTransportClient.TransportMode.DETACHED_DAEMON) {
                    lastAdbNotice = "Re-attached to Detached Daemon (PID ${status.daemonPid})."
                    if (activeMode == MODE_APPS && loadedApps.isEmpty() && !isAppsLoading) {
                        loadInstalledApps()
                    }
                } else if (status.versionMismatchRestartPending && localAdbEngine?.isConnected() == true) {
                    onDaemonStartOrRestartClicked(isRestart = true)
                }
                refresh()
            }
        }
    }

    private fun startUptimeTicker() {
        stopUptimeTicker()
        val r = object : Runnable {
            override fun run() {
                if (isDetached.get() || !uiBuilt) return
                if (transportClient?.isDaemonAlive() == true) {
                    updateHeroTelemetryOnly()
                }
                mainHandler.postDelayed(this, 5_000L)
            }
        }
        lastUptimeTickRunnable = r
        mainHandler.postDelayed(r, 5_000L)
    }

    private fun stopUptimeTicker() {
        lastUptimeTickRunnable?.let { mainHandler.removeCallbacks(it) }
        lastUptimeTickRunnable = null
    }

    private fun registerPairingStatusReceiver() {
        if (pairingStatusReceiver != null) return
        val rx = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (isDetached.get()) return
                when (intent.action) {
                    AdbPairingService.ACTION_CONNECT_PORT_FOUND -> {
                        val port = intent.getIntExtra(AdbPairingService.EXTRA_PORT, 0)
                        if (port in 1..65535) {
                            discoveredConnectPort = port
                            lastAdbNotice = "mDNS discovered connect port $port."
                            mainHandler.post {
                                if (!isDetached.get()) refresh()
                            }
                        }
                    }
                    else -> {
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
            }
        }
        pairingStatusReceiver = rx
        val filter = IntentFilter().apply {
            addAction(AdbPairingService.ACTION_PAIRING_STATUS)
            addAction(AdbPairingService.ACTION_CONNECT_PORT_FOUND)
        }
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
        accordionCards.clear()
        accordionHeaders.clear()
        accordionBodies.clear()
        accordionChevrons.clear()
        accordionTitles.clear()
        accordionBadges.clear()
        accordionDividers.clear()
        appFilterButtons.clear()
        animScaleButtons.clear()

        // COMPACT LIVE STATUS HERO (always visible, 360dp-safe single action strip)
        val heroCard = createCard()
        hostContainer.addView(heroCard)

        val heroTopRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        viewAdbStatusDot = View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(10), dp(10)).apply { marginEnd = dp(8) }
        }
        heroTopRow.addView(viewAdbStatusDot)

        tvAdbModeTitle = TextView(activity).apply {
            text = "Disconnected"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(null, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) }
        }
        themedPrimaryTexts.add(tvAdbModeTitle)
        heroTopRow.addView(tvAdbModeTitle)

        tvAdbStatusBadge = TextView(activity).apply {
            text = "UNPAIRED"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            fontFeatureSettings = "tnum"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(8), dp(3), dp(8), dp(3))
        }
        heroTopRow.addView(tvAdbStatusBadge)
        heroCard.addView(heroTopRow)

        tvAdbStatusSub = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(5), 0, dp(8))
        }
        themedMutedTexts.add(tvAdbStatusSub)
        heroCard.addView(tvAdbStatusSub)

        // 360dp-safe single-row action strip: Start | Restart | Stop | Pair
        val actionStrip = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun makeHeroActionBtn(label: String, onClick: () -> Unit): Button = Button(activity).apply {
            isAllCaps = false
            text = label
            minWidth = 0
            minimumWidth = 0
            minHeight = dp(48)
            minimumHeight = dp(48)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(2), 0, dp(2), 0)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { onClick() }
        }
        btnDaemonStart = makeHeroActionBtn("Start") { onDaemonStartOrRestartClicked(isRestart = false) }
        btnDaemonRestart = makeHeroActionBtn("Restart") { onDaemonStartOrRestartClicked(isRestart = true) }
        btnDaemonStop = makeHeroActionBtn("Stop") { onDaemonStopClicked() }
        btnAdbPair = makeHeroActionBtn("Pair") { startNotificationPairingFlow() }

        actionStrip.addView(btnDaemonStart, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(4) })
        actionStrip.addView(btnDaemonRestart, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(4) })
        actionStrip.addView(btnDaemonStop, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(4) })
        actionStrip.addView(btnAdbPair, LinearLayout.LayoutParams(0, dp(48), 1f))
        heroCard.addView(actionStrip, matchWrap())

        // TOP-LEVEL BANNER 1: API < 31 Notice (never hidden in accordion)
        apiWarningCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            visibility = View.GONE
        }
        tvApiWarningText = TextView(activity).apply {
            text = "Android 12+ (API 31+) is required for TLS 1.3 Wireless Debugging. Native APK Installer, Accessibility Auto-Cleaner & Sandbox Shell remain active."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
        }
        apiWarningCard.addView(tvApiWarningText)
        hostContainer.addView(apiWarningCard, matchWrap(top = dp(8)))

        // TOP-LEVEL BANNER 2: 2-Tap Post-Reboot Re-Wake Card (never hidden in accordion)
        rebootCard = createCard(topMargin = dp(8)).apply { visibility = View.GONE }
        val rebootTitle = TextView(activity).apply {
            text = "Post-Reboot Re-Wake (2 Taps)"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTypeface(null, Typeface.BOLD)
        }
        themedPrimaryTexts.add(rebootTitle)
        rebootCard.addView(rebootTitle)
        tvRebootHint = TextView(activity).apply {
            text = "Android cleared the previous UID 2000 process on reboot. Toggle Wireless Debugging on while mDNS listens, then tap Start Daemon."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(4), 0, dp(8))
        }
        themedMutedTexts.add(tvRebootHint)
        rebootCard.addView(tvRebootHint)
        val rebootBtns = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        btnRebootStep1 = Button(activity).apply {
            isAllCaps = false
            text = "1. Wireless Debug"
            minWidth = 0
            minHeight = dp(48)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener {
                runCatching { AdbPairingService.startConnectDiscovery(activity) }
                lastAdbNotice = "Listening for _adb-tls-connect._tcp via mDNS…"
                openDeveloperOptionsSafe()
                refresh()
            }
        }
        btnRebootStep2 = Button(activity).apply {
            isAllCaps = false
            text = "2. Start Daemon"
            minWidth = 0
            minHeight = dp(48)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { onDaemonStartOrRestartClicked(isRestart = false) }
        }
        rebootBtns.addView(btnRebootStep1, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(6) })
        rebootBtns.addView(btnRebootStep2, LinearLayout.LayoutParams(0, dp(48), 1f))
        rebootCard.addView(rebootBtns, matchWrap())
        hostContainer.addView(rebootCard)

        // 5 COLLAPSIBLE ACCORDION SECTIONS (default: Quick Shell expanded, 4 collapsed)
        shellCardContainer = createAccordionSection(SEC_SHELL, "Quick Shell", "Sandbox")
        buildShellCard(shellCardContainer)

        val appsInstallerBody = createAccordionSection(SEC_APPS, "Apps & APK Installer", "Native")
        appsCardContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        appsInstallerBody.addView(appsCardContainer, matchWrap())
        buildAppsCard(appsCardContainer)

        val innerDivider = View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                topMargin = dp(14)
                bottomMargin = dp(14)
            }
        }
        accordionDividers.add(innerDivider)
        appsInstallerBody.addView(innerDivider)

        installerCardContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        appsInstallerBody.addView(installerCardContainer, matchWrap())
        buildInstallerCard(installerCardContainer)

        tweaksCardContainer = createAccordionSection(SEC_TWEAKS, "Power Tweaks & Cache Cleaner", "Dual")
        buildTweaksCard(tweaksCardContainer)

        brokerCardContainer = createAccordionSection(SEC_BROKER, "Authorized Apps, Termux & Audit", "Bridge OFF")
        buildBrokerCard(brokerCardContainer)

        connectionCardContainer = createAccordionSection(SEC_CONNECTION, "Connection & Daemon Settings", "Unpaired")
        buildConnectionCard(connectionCardContainer)
    }

    private fun createAccordionSection(idx: Int, title: String, initialBadge: String): LinearLayout {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(52)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            isClickable = true
            isFocusable = true
            setOnClickListener { toggleAccordionSection(idx) }
        }
        val chevron = TextView(activity).apply {
            text = if (sectionExpanded[idx]) "▾" else "▸"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(dp(20), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(4) }
        }
        val tvTitle = TextView(activity).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTypeface(null, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
        }
        val badge = TextView(activity).apply {
            text = initialBadge
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            fontFeatureSettings = "tnum"
            maxLines = 1
            setPadding(dp(8), dp(3), dp(8), dp(3))
        }
        header.addView(chevron)
        header.addView(tvTitle)
        header.addView(badge)
        card.addView(header, matchWrap())

        val divider = View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
            visibility = if (sectionExpanded[idx]) View.VISIBLE else View.GONE
        }
        accordionDividers.add(divider)
        card.addView(divider)

        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(12))
            visibility = if (sectionExpanded[idx]) View.VISIBLE else View.GONE
        }
        card.addView(body, matchWrap())

        accordionCards.add(card)
        accordionHeaders.add(header)
        accordionBodies.add(body)
        accordionChevrons.add(chevron)
        accordionTitles.add(tvTitle)
        accordionBadges.add(badge)

        hostContainer.addView(card, matchWrap(top = dp(8)))
        return body
    }

    private fun buildConnectionCard(card: LinearLayout) {
        // Compact tnum telemetry strip: PID | Uptime | Port
        val heroMetrics = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        themedSubCards.add(heroMetrics)
        fun makeHeroStat(initial: String): TextView = TextView(activity).apply {
            text = initial
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            fontFeatureSettings = "tnum"
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        tvHeroPid = makeHeroStat("PID —")
        tvHeroUptime = makeHeroStat("UP —")
        tvHeroPort = makeHeroStat("PORT —")
        themedPrimaryTexts.add(tvHeroPid)
        themedPrimaryTexts.add(tvHeroUptime)
        themedPrimaryTexts.add(tvHeroPort)
        heroMetrics.addView(tvHeroPid)
        heroMetrics.addView(tvHeroUptime)
        heroMetrics.addView(tvHeroPort)
        card.addView(heroMetrics, matchWrap(bottom = dp(8)))

        // Detached Daemon Toggle row
        val toggleRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
        }
        val toggleLabel = TextView(activity).apply {
            text = "Detached Daemon (survives Wireless Debugging off)"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
        }
        themedMutedTexts.add(toggleLabel)
        switchDetachedMode = Switch(activity).apply {
            isChecked = transportClient?.isDetachedModeEnabled() ?: true
            minHeight = dp(48)
            minWidth = dp(48)
            setOnCheckedChangeListener { _, checked ->
                transportClient?.setDetachedModeEnabled(checked)
                lastAdbNotice = if (checked) {
                    "Detached Daemon enabled — UID 2000 persists after Wireless Debugging closes."
                } else {
                    "Detached Daemon disabled — uses direct Wireless ADB only."
                }
                updateAdbHeaderUi()
            }
        }
        toggleRow.addView(toggleLabel)
        toggleRow.addView(switchDetachedMode)
        card.addView(toggleRow, matchWrap(bottom = dp(8)))

        // Wireless Debugging pairing & manual Pair (Port + 6-digit code)
        val pairRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        btnAdbPairDetail = Button(activity).apply {
            isAllCaps = false
            text = "Pair (Notify)"
            minWidth = 0
            minHeight = dp(48)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { startNotificationPairingFlow() }
        }
        btnAdbManualPair = Button(activity).apply {
            isAllCaps = false
            text = "Manual Pair"
            minWidth = 0
            minHeight = dp(48)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { showManualPairDialog() }
        }
        themedSecondaryButtons.add(btnAdbManualPair)
        pairRow.addView(btnAdbPairDetail, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(6) })
        pairRow.addView(btnAdbManualPair, LinearLayout.LayoutParams(0, dp(48), 1f))
        card.addView(pairRow, matchWrap(bottom = dp(6)))

        // Connect / Port (mDNS fallback) / Unpair
        val connRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        btnAdbConnectToggle = Button(activity).apply {
            isAllCaps = false
            text = "Connect ADB"
            minWidth = 0
            minHeight = dp(48)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { onConnectToggleClicked() }
        }
        btnAdbManualConnect = Button(activity).apply {
            isAllCaps = false
            text = "Port…"
            minWidth = dp(64)
            minHeight = dp(48)
            maxLines = 1
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { showManualConnectDialog() }
        }
        btnAdbUnpair = Button(activity).apply {
            isAllCaps = false
            text = "Unpair"
            minWidth = dp(68)
            minHeight = dp(48)
            maxLines = 1
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { confirmUnpairDialog() }
        }
        themedSecondaryButtons.add(btnAdbManualConnect)
        connRow.addView(btnAdbConnectToggle, LinearLayout.LayoutParams(0, dp(48), 1.3f).apply { marginEnd = dp(6) })
        connRow.addView(btnAdbManualConnect, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply { marginEnd = dp(6) })
        connRow.addView(btnAdbUnpair, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)))
        card.addView(connRow, matchWrap(bottom = dp(10)))

        // Keepalive / battery optimization guidance & diagnostics box
        val diagBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        themedSubCards.add(diagBox)
        diagBox.addView(TextView(activity).apply {
            text = "Keepalive & Diagnostics"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            themedPrimaryTexts.add(this)
        })
        tvConnDiagSummary = TextView(activity).apply {
            val wifiOk = runCatching {
                val cm = activity.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
                val net = cm?.activeNetwork
                val caps = if (net != null) cm.getNetworkCapabilities(net) else null
                caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
            }.getOrDefault(false)
            val devOk = runCatching { Settings.Global.getInt(activity.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1 }.getOrDefault(false)
            val batOk = runCatching { (activity.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager)?.isIgnoringBatteryOptimizations(activity.packageName) == true }.getOrDefault(false)
            text = "Checklist: Wi-Fi=${if (wifiOk) "ON" else "OFF"} · DevOpts=${if (devOk) "ON" else "Check"} · Battery=${if (batOk) "Unrestricted" else "Restricted"}\nIf pairing drops, keep Wireless Debugging open and tap 1-Tap Reconnect."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(0, dp(4), 0, dp(8))
            themedMutedTexts.add(this)
        }
        diagBox.addView(tvConnDiagSummary)
        val btnQuickReconnect = Button(activity).apply {
            isAllCaps = false
            text = "1-Tap Reconnect"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener {
                val rememberedPort = localAdbEngine?.getRememberedPort() ?: 0
                if (rememberedPort in 1..65535) {
                    val host = localAdbEngine?.getRememberedHost() ?: LocalAdbEngine.LOOPBACK_HOST
                    lastAdbNotice = "Reconnecting to $host:$rememberedPort…"
                    updateAdbHeaderUi()
                    localAdbEngine?.connectManual(host, rememberedPort) { res ->
                        mainHandler.post {
                            if (isDetached.get()) return@post
                            if (res is LocalAdbEngine.ConnectResult.Connected) {
                                lastAdbNotice = "Reconnected to ${res.endpoint}"
                                refresh()
                            } else if (res is LocalAdbEngine.ConnectResult.Error) {
                                lastAdbNotice = res.message
                                refresh()
                            }
                        }
                    }
                } else {
                    onConnectToggleClicked()
                }
            }
        }
        themedSecondaryButtons.add(btnQuickReconnect)
        diagBox.addView(btnQuickReconnect, matchWrap())

        val tvReadinessStatus = TextView(activity).apply {
            text = "Readiness export: ready"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setTextColor(FerriteThemeTokens.TEXT_SECONDARY)
            setPadding(0, dp(6), 0, dp(4))
        }
        val btnExportReadiness = Button(activity).apply {
            isAllCaps = false
            text = "Export Readiness JSON"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(FerriteThemeTokens.TEXT_PRIMARY)
            background = FerriteThemeTokens.glassPillDrawable(
                density = activity.resources.displayMetrics.density,
                active = true,
                accent = FerriteThemeTokens.ACCENT_BLUE
            )
            setOnClickListener {
                FerriteExecutors.executeIo {
                    val appCtx = activity.applicationContext
                    val mem = MemoryPressureAndroidHelper.sample(appCtx)
                    val memDecision = MemoryPressureGuard.decideActions(
                        level = MemoryPressureGuard.LEVEL_NONE,
                        availableRamMb = mem.availableRamMb,
                        totalRamMb = mem.totalRamMb,
                        isLowMemory = mem.isLowMemory,
                        thermalSevere = mem.thermalSevere
                    )
                    val wifiOk = runCatching {
                        val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
                        val net = cm?.activeNetwork
                        val caps = if (net != null) cm.getNetworkCapabilities(net) else null
                        caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
                    }.getOrDefault(false)
                    val devOk = runCatching {
                        Settings.Global.getInt(appCtx.contentResolver, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1
                    }.getOrDefault(false)
                    val batOk = runCatching {
                        (appCtx.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager)
                            ?.isIgnoringBatteryOptimizations(appCtx.packageName) == true
                    }.getOrDefault(false)
                    val voiceMgr = VoiceModelManager(appCtx)
                    val voiceFacade = NeuralVoiceFacade(appCtx)
                    val json = ReadinessDiagnostics.buildReadinessJson(
                        ReadinessDiagnostics.ReadinessSnapshot(
                            timestampMs = System.currentTimeMillis(),
                            versionName = BuildConfig.VERSION_NAME,
                            versionCode = BuildConfig.VERSION_CODE,
                            apiLevel = Build.VERSION.SDK_INT,
                            memoryTier = memDecision.tier.name,
                            memoryReason = memDecision.reason,
                            availableRamMb = mem.availableRamMb,
                            totalRamMb = mem.totalRamMb,
                            isLowMemory = mem.isLowMemory,
                            thermalSevere = mem.thermalSevere,
                            wifiConnected = wifiOk,
                            devOptionsEnabled = devOk,
                            batteryUnrestricted = batOk,
                            accessibilityEnabled = FloatingAccessibilityService.isRunning(),
                            daemonRunning = isAdbConnected(),
                            termuxBridgeActive = termuxBridge?.isRunning() == true,
                            logScrubberSelfTestOk = LogScrubber.selfTest(),
                            privacyStampCacheSize = PrivacyFrameGuard.OutboundFrameStampCache.size(),
                            voiceAsrEdition = if (NativeAsrBridge.isNativeAvailable()) "full" else "core",
                            voiceInstalledModelCount = runCatching { voiceMgr.installedModelCount() }.getOrDefault(0),
                            voiceActiveSlotA = voiceFacade.activeAsrSlotA() ?: VoiceLabController.BASELINE_ANDROID_STT,
                            voiceActiveSlotB = voiceFacade.activeAsrSlotB() ?: "none",
                            voiceClipCount = runCatching { VoiceLabController.countSavedClips(appCtx) }.getOrDefault(0),
                            voiceFreeSpaceMb = runCatching { voiceMgr.availableFreeSpaceBytes() / (1024L * 1024L) }.getOrDefault(0L)
                        )
                    )
                    lastReadinessJson = json
                    val target = java.io.File(
                        java.io.File(appCtx.filesDir, ReadinessDiagnostics.DIAGNOSTICS_SUBDIR),
                        ReadinessDiagnostics.READINESS_FILE_NAME
                    )
                    val ok = SecretBoundaryGuard.writePrivate0600Atomic(
                        target = target,
                        bytes = json.toByteArray(Charsets.UTF_8)
                    )
                    mainHandler.post {
                        if (isDetached.get()) return@post
                        tvReadinessStatus.text = if (ok) {
                            "Saved files/${ReadinessDiagnostics.DIAGNOSTICS_SUBDIR}/${ReadinessDiagnostics.READINESS_FILE_NAME} (${json.length} B)"
                        } else {
                            "Export failed (check app storage)"
                        }
                        tvReadinessStatus.setTextColor(
                            if (ok) FerriteThemeTokens.STATUS_SUCCESS else FerriteThemeTokens.STATUS_ERROR
                        )
                    }
                }
            }
        }
        val btnCopyReadiness = Button(activity).apply {
            isAllCaps = false
            text = "Copy Readiness Summary"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener {
                if (AppLockManager.isDuressSessionActive()) return@setOnClickListener
                val summary = lastReadinessJson.ifBlank {
                    val mem = MemoryPressureAndroidHelper.sample(activity.applicationContext)
                    val voiceMgr = VoiceModelManager(activity.applicationContext)
                    val voiceFacade = NeuralVoiceFacade(activity.applicationContext)
                    ReadinessDiagnostics.buildReadinessJson(
                        ReadinessDiagnostics.ReadinessSnapshot(
                            timestampMs = System.currentTimeMillis(),
                            versionName = BuildConfig.VERSION_NAME,
                            versionCode = BuildConfig.VERSION_CODE,
                            apiLevel = Build.VERSION.SDK_INT,
                            memoryTier = MemoryPressureAndroidHelper.evaluate(activity.applicationContext, 0).tier.name,
                            memoryReason = "snapshot",
                            availableRamMb = mem.availableRamMb,
                            totalRamMb = mem.totalRamMb,
                            isLowMemory = mem.isLowMemory,
                            thermalSevere = mem.thermalSevere,
                            wifiConnected = false,
                            devOptionsEnabled = false,
                            batteryUnrestricted = false,
                            accessibilityEnabled = FloatingAccessibilityService.isRunning(),
                            daemonRunning = isAdbConnected(),
                            termuxBridgeActive = termuxBridge?.isRunning() == true,
                            logScrubberSelfTestOk = LogScrubber.selfTest(),
                            privacyStampCacheSize = PrivacyFrameGuard.OutboundFrameStampCache.size(),
                            voiceAsrEdition = if (NativeAsrBridge.isNativeAvailable()) "full" else "core",
                            voiceInstalledModelCount = runCatching { voiceMgr.installedModelCount() }.getOrDefault(0),
                            voiceActiveSlotA = voiceFacade.activeAsrSlotA() ?: VoiceLabController.BASELINE_ANDROID_STT,
                            voiceActiveSlotB = voiceFacade.activeAsrSlotB() ?: "none",
                            voiceClipCount = runCatching { VoiceLabController.countSavedClips(activity.applicationContext) }.getOrDefault(0),
                            voiceFreeSpaceMb = runCatching { voiceMgr.availableFreeSpaceBytes() / (1024L * 1024L) }.getOrDefault(0L)
                        )
                    )
                }
                val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("FERRITE Readiness", summary))
                tvReadinessStatus.text = "Copied scrubbed readiness summary (${summary.length} B)"
                tvReadinessStatus.setTextColor(FerriteThemeTokens.ACCENT_CYAN)
                Toast.makeText(activity, "Readiness summary copied", Toast.LENGTH_SHORT).show()
            }
        }
        val btnResetPositions = Button(activity).apply {
            isAllCaps = false
            text = "Reset Floating Positions"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener {
                if (AppLockManager.isDuressSessionActive()) return@setOnClickListener
                val p = FloatingVolumeService.openCanonicalPrefs(activity)
                p.edit()
                    .remove(FloatingVolumeService.KEY_POS_X_PORTRAIT)
                    .remove(FloatingVolumeService.KEY_POS_Y_PORTRAIT)
                    .remove(FloatingVolumeService.KEY_POS_X_LANDSCAPE)
                    .remove(FloatingVolumeService.KEY_POS_Y_LANDSCAPE)
                    .remove(FloatingVolumeService.KEY_BRIGHTNESS_POS_X_PORTRAIT)
                    .remove(FloatingVolumeService.KEY_BRIGHTNESS_POS_Y_PORTRAIT)
                    .remove(FloatingVolumeService.KEY_BRIGHTNESS_POS_X_LANDSCAPE)
                    .remove(FloatingVolumeService.KEY_BRIGHTNESS_POS_Y_LANDSCAPE)
                    .remove(SmartScreenshotController.KEY_ORB_PORT_X)
                    .remove(SmartScreenshotController.KEY_ORB_PORT_Y)
                    .remove(SmartScreenshotController.KEY_ORB_LAND_X)
                    .remove(SmartScreenshotController.KEY_ORB_LAND_Y)
                    .remove(LocalAiAgentController.KEY_AI_ORB_PORT_X)
                    .remove(LocalAiAgentController.KEY_AI_ORB_PORT_Y)
                    .remove(LocalAiAgentController.KEY_AI_ORB_LAND_X)
                    .remove(LocalAiAgentController.KEY_AI_ORB_LAND_Y)
                    .apply()
                tvReadinessStatus.text = "Floating orb & edge handle positions reset to defaults."
                tvReadinessStatus.setTextColor(FerriteThemeTokens.STATUS_SUCCESS)
                Toast.makeText(activity, "Floating positions reset", Toast.LENGTH_SHORT).show()
            }
        }
        themedSecondaryButtons.add(btnCopyReadiness)
        themedSecondaryButtons.add(btnResetPositions)
        diagBox.addView(btnExportReadiness, matchWrap(top = dp(6)))
        diagBox.addView(btnCopyReadiness, matchWrap(top = dp(6)))
        diagBox.addView(btnResetPositions, matchWrap(top = dp(6)))
        diagBox.addView(tvReadinessStatus, matchWrap())
        card.addView(diagBox, matchWrap())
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
        val filters = listOf("User (-3)", "System (-s)", "Frozen (-d)", "Large Cache", "Recent")
        filters.forEachIndexed { idx, label ->
            val btn = Button(activity).apply {
                isAllCaps = false
                text = label
                minWidth = dp(88)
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

        batchAppsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
            setPadding(0, 0, 0, dp(8))
        }
        btnBatchFreeze = Button(activity).apply {
            isAllCaps = false
            text = "Freeze Sel"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { runBatchPackageAction(freeze = true) }
        }
        btnBatchStop = Button(activity).apply {
            isAllCaps = false
            text = "Stop Sel"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { runBatchPackageAction(freeze = false) }
        }
        btnBatchClearSel = Button(activity).apply {
            isAllCaps = false
            text = "Clear"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener {
                selectedBatchPackages.clear()
                renderAppsList()
            }
        }
        themedSecondaryButtons.add(btnBatchFreeze)
        themedSecondaryButtons.add(btnBatchStop)
        themedSecondaryButtons.add(btnBatchClearSel)
        batchAppsRow.addView(btnBatchFreeze, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        batchAppsRow.addView(btnBatchStop, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        batchAppsRow.addView(btnBatchClearSel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        card.addView(batchAppsRow, matchWrap())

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

        val presetHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val presetLabel = TextView(activity).apply {
            text = "Quick presets & custom snippets"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        themedMutedTexts.add(presetLabel)
        val btnSaveSnippet = Button(activity).apply {
            isAllCaps = false
            text = "+ Save Snippet"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { showSaveShellSnippetDialog() }
        }
        themedSecondaryButtons.add(btnSaveSnippet)
        presetHeader.addView(presetLabel)
        presetHeader.addView(btnSaveSnippet)
        shellCard.addView(presetHeader, matchWrap(bottom = dp(4)))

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
            minWidth = dp(56)
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { copyShellOutput() }
        }
        btnSaveShellLog = Button(activity).apply {
            isAllCaps = false
            text = "Save Log"
            minWidth = dp(64)
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { saveShellLogToFiles() }
        }
        btnClearShellOutput = Button(activity).apply {
            isAllCaps = false
            text = "Clear"
            minWidth = dp(56)
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { clearShellOutput() }
        }
        themedSecondaryButtons.add(btnCopyShellOutput)
        themedSecondaryButtons.add(btnSaveShellLog)
        themedSecondaryButtons.add(btnClearShellOutput)

        runRow.addView(btnRunShell, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) })
        runRow.addView(btnStopShell, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f).apply { marginEnd = dp(4) })
        runRow.addView(btnCopyShellOutput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(4) })
        runRow.addView(btnSaveShellLog, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(4) })
        runRow.addView(btnClearShellOutput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        shellCard.addView(runRow, matchWrap(bottom = dp(6)))

        val histRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val histScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            addView(histRow)
        }
        recentShellRow = histRow
        recentShellScroll = histScroll
        shellCard.addView(histScroll, matchWrap(bottom = dp(6)))

        val filterConsoleRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        etShellSearch = EditText(activity).apply {
            hint = "Filter output lines…"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            minHeight = dp(48)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    shellSearchQuery = s?.toString()?.trim().orEmpty()
                    renderFilteredShellOutput()
                }
            })
        }
        btnShellZoomOut = Button(activity).apply {
            isAllCaps = false
            text = "A-"
            minWidth = dp(48)
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setOnClickListener {
                shellFontSp = (shellFontSp - 1.5f).coerceIn(9f, 18f)
                tvShellOutput.setTextSize(TypedValue.COMPLEX_UNIT_SP, shellFontSp)
            }
        }
        btnShellZoomIn = Button(activity).apply {
            isAllCaps = false
            text = "A+"
            minWidth = dp(48)
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setOnClickListener {
                shellFontSp = (shellFontSp + 1.5f).coerceIn(9f, 18f)
                tvShellOutput.setTextSize(TypedValue.COMPLEX_UNIT_SP, shellFontSp)
            }
        }
        themedSecondaryButtons.add(btnShellZoomOut)
        themedSecondaryButtons.add(btnShellZoomIn)
        filterConsoleRow.addView(etShellSearch, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) })
        filterConsoleRow.addView(btnShellZoomOut, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(4) })
        filterConsoleRow.addView(btnShellZoomIn, LinearLayout.LayoutParams(dp(48), dp(48)))
        shellCard.addView(filterConsoleRow, matchWrap(bottom = dp(6)))

        val levelScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            tag = "storage_interactive_horizontal"
        }
        val levelRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("ALL", "E", "W", "I", "D", "V").forEachIndexed { idx, lvl ->
            val b = Button(activity).apply {
                isAllCaps = false
                text = lvl
                minWidth = dp(48)
                minHeight = dp(48)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                setOnClickListener {
                    shellLevelFilter = lvl
                    renderFilteredShellOutput()
                }
            }
            shellLevelButtons.add(b)
            themedSecondaryButtons.add(b)
            levelRow.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply {
                if (idx < 5) marginEnd = dp(4)
            })
        }
        levelScroll.addView(levelRow)
        shellCard.addView(levelScroll, matchWrap(bottom = dp(6)))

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
        shellOutputHScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = true
            isFillViewport = true
            tag = "storage_interactive_horizontal"
        }
        tvShellOutput = TextView(activity).apply {
            text = "Output appears here."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, shellFontSp)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setTextIsSelectable(true)
        }
        shellOutputHScroll.addView(tvShellOutput)
        scrollShellOutput.addView(shellOutputHScroll)
        outputBox.addView(scrollShellOutput)
        shellCard.addView(outputBox, matchWrap())
    }

    private fun updateHeroTelemetryOnly() {
        val status = transportClient?.getCurrentStatus() ?: return
        val portVal = if (discoveredConnectPort in 1..65535) discoveredConnectPort else status.activePort
        tvHeroPid.text = if (status.daemonPid > 0) "PID ${status.daemonPid}" else "PID —"
        tvHeroUptime.text = if (status.startedAtElapsedMs > 0L) {
            val secs = ((SystemClock.elapsedRealtime() - status.startedAtElapsedMs) / 1000L).coerceAtLeast(0L)
            val m = secs / 60L
            val h = m / 60L
            if (h > 0L) "UP ${h}h${m % 60L}m" else "UP ${m}m${secs % 60L}s"
        } else "UP —"
        tvHeroPort.text = if (portVal in 1..65535) "PORT $portVal" else "PORT —"
    }

    private fun updateAdbHeaderUi() {
        val supported = isAdbSupported()
        val status = transportClient?.getCurrentStatus()
        val mode = status?.mode ?: DaemonTransportClient.TransportMode.STOPPED
        val connected = mode != DaemonTransportClient.TransportMode.STOPPED
        val adbDirect = localAdbEngine?.isConnected() == true
        val paired = isAdbPaired()
        val rememberedPort = localAdbEngine?.getRememberedPort() ?: 0
        val portVal = if (discoveredConnectPort in 1..65535) discoveredConnectPort else (status?.activePort ?: 0)

        updateHeroTelemetryOnly()
        apiWarningCard.visibility = if (!supported) View.VISIBLE else View.GONE
        rebootCard.visibility = if (supported && paired && status?.rebootDetected == true && !connected) View.VISIBLE else View.GONE
        if (discoveredConnectPort in 1..65535) {
            tvRebootHint.text = "mDNS found Wireless Debugging port $discoveredConnectPort. Tap 2. Start Daemon to resume UID 2000."
        }

        if (!supported) {
            tvAdbModeTitle.text = "API 31+ Required"
            tvAdbStatusBadge.text = "API <31"
            tvAdbStatusSub.text = "Native Installer, Accessibility Cleaner & Sandbox Shell active."
            btnDaemonStart.isEnabled = false
            btnDaemonRestart.isEnabled = false
            btnDaemonStop.isEnabled = false
            btnAdbPair.isEnabled = false
            btnAdbPairDetail.isEnabled = false
            btnAdbManualPair.isEnabled = false
            btnAdbConnectToggle.isEnabled = false
            btnAdbManualConnect.isEnabled = false
            btnAdbUnpair.isEnabled = false
            tvInstallModeBadge.text = "Sandbox mode · Native PackageInstaller"
            tvShellModeBadge.text = "Sandbox sh runner"
            tvSandboxNotice.text = "Sandbox notice: Runs as an unprivileged app process inside filesDir. Android 12+ is required for Wireless Debugging UID 2000."
            tvConnDiagSummary.text = "Device is below API 31 (Android 12). Wireless Debugging pairing requires TLS 1.3 support on Android 12+."
            updateAccordionBadges()
            return
        }

        btnDaemonStart.isEnabled = paired && mode != DaemonTransportClient.TransportMode.DETACHED_DAEMON
        btnDaemonRestart.isEnabled = paired && connected
        btnDaemonStop.isEnabled = connected
        btnAdbPair.isEnabled = !adbDirect
        btnAdbPairDetail.isEnabled = !adbDirect
        btnAdbManualPair.isEnabled = !adbDirect
        btnAdbConnectToggle.isEnabled = paired || adbDirect
        btnAdbConnectToggle.text = if (adbDirect) "Disconnect" else "Connect ADB"
        btnAdbManualConnect.isEnabled = paired && !adbDirect
        btnAdbUnpair.isEnabled = paired

        when (mode) {
            DaemonTransportClient.TransportMode.DETACHED_DAEMON -> {
                tvAdbModeTitle.text = "Detached Daemon"
                tvAdbStatusBadge.text = when {
                    status != null && status.daemonPid > 0 && portVal in 1..65535 -> "PID ${status.daemonPid} · :$portVal"
                    status != null && status.daemonPid > 0 -> "PID ${status.daemonPid}"
                    else -> "UID 2000"
                }
                tvAdbStatusSub.text = lastAdbNotice.ifBlank { status?.detail ?: "Running detached UID 2000 process." }
                tvInstallModeBadge.text = "UID 2000 Silent Installer (Detached Daemon)"
                tvShellModeBadge.text = "Privileged UID 2000 Shell (Detached)"
                tvSandboxNotice.text = "Connected via Detached Daemon (UID 2000). Persists after closing Wireless Debugging and survives app UI restarts."
                tvConnDiagSummary.text = "Healthy • Detached Daemon PID ${status?.daemonPid ?: 0}. Disable battery restrictions so the OS keeps UID 2000 responsive."
            }
            DaemonTransportClient.TransportMode.WIRELESS_ADB -> {
                tvAdbModeTitle.text = "Wireless ADB"
                tvAdbStatusBadge.text = if (portVal in 1..65535) "UID 2000 · :$portVal" else "UID 2000"
                tvAdbStatusSub.text = lastAdbNotice.ifBlank { status?.detail ?: "Direct Wireless ADB active." }
                tvInstallModeBadge.text = "UID 2000 Silent Installer (shell,v2,raw)"
                tvShellModeBadge.text = "Privileged UID 2000 Shell"
                tvSandboxNotice.text = "Connected to Wireless Debugging (UID 2000). Tap Start to spawn the persistent Detached Daemon."
                tvConnDiagSummary.text = "Direct Wireless ADB active. Tap Start in the hero bar to detach into a persistent UID 2000 daemon."
            }
            DaemonTransportClient.TransportMode.STOPPED -> {
                tvAdbModeTitle.text = "Disconnected"
                tvAdbStatusBadge.text = when {
                    portVal in 1..65535 && paired -> "PORT $portVal"
                    paired -> "PAIRED"
                    else -> "UNPAIRED"
                }
                val portNote = if (rememberedPort in 1..65535) "Remembered port: $rememberedPort (mDNS fallback enabled)." else "Tap Start or Connect ADB to discover active port."
                tvAdbStatusSub.text = lastAdbNotice.ifBlank {
                    if (paired) portNote else "Tap Pair to enter the 6-digit Wireless Debugging code."
                }
                tvInstallModeBadge.text = "Sandbox mode · Native PackageInstaller"
                tvShellModeBadge.text = "Sandbox sh runner"
                tvSandboxNotice.text = "Stopped: Falling back to unprivileged sandbox sh inside filesDir. Pair & start UID 2000 above for full system controls."
                tvConnDiagSummary.text = "If pairing or keepalive drops, disable battery restrictions for Ferrite, keep Developer Options enabled, and re-run Pair or Port… while Wireless Debugging is open."
            }
        }
        updateAccordionBadges()
    }

    private fun updateAdbStatusBadgeColor() {
        val mode = transportClient?.getCurrentStatus()?.mode ?: DaemonTransportClient.TransportMode.STOPPED
        val paired = isAdbPaired()
        val supported = isAdbSupported()
        val dotHex = when {
            !supported -> "#F59E0B"
            mode == DaemonTransportClient.TransportMode.DETACHED_DAEMON -> "#14B8A6"
            mode == DaemonTransportClient.TransportMode.WIRELESS_ADB -> "#10B981"
            paired -> "#38BDF8"
            else -> "#64748B"
        }
        viewAdbStatusDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor(dotHex))
        }
        val bgHex = when {
            !supported -> if (isDark) "#231B12" else "#FEF3C7"
            mode == DaemonTransportClient.TransportMode.DETACHED_DAEMON -> if (isDark) "#0B2926" else "#CCFBF1"
            mode == DaemonTransportClient.TransportMode.WIRELESS_ADB -> if (isDark) "#0F2922" else "#DCFCE7"
            paired -> if (isDark) "#132229" else "#E0F2FE"
            else -> if (isDark) "#16161D" else "#F1F5F9"
        }
        val strokeHex = when {
            !supported -> "#F59E0B"
            mode == DaemonTransportClient.TransportMode.DETACHED_DAEMON -> "#14B8A6"
            mode == DaemonTransportClient.TransportMode.WIRELESS_ADB -> "#10B981"
            paired -> "#0284C7"
            else -> if (isDark) "#262D40" else "#CBD5E1"
        }
        val txtHex = when {
            !supported -> if (isDark) "#FCD34D" else "#92400E"
            mode == DaemonTransportClient.TransportMode.DETACHED_DAEMON -> if (isDark) "#5EEAD4" else "#0F766E"
            mode == DaemonTransportClient.TransportMode.WIRELESS_ADB -> if (isDark) "#6EE7B7" else "#065F46"
            paired -> if (isDark) "#38BDF8" else "#0369A1"
            else -> if (isDark) "#8A8A98" else "#475569"
        }
        tvAdbStatusBadge.background = makeRoundedBg(bgHex, strokeHex, 99f)
        tvAdbStatusBadge.setTextColor(Color.parseColor(txtHex))
    }

    private fun loadAccordionPrefs() {
        sectionExpanded[SEC_SHELL] = prefs.getBoolean(PREF_SEC_SHELL_OPEN, true)
        sectionExpanded[SEC_APPS] = prefs.getBoolean(PREF_SEC_APPS_OPEN, false)
        sectionExpanded[SEC_TWEAKS] = prefs.getBoolean(PREF_SEC_TWEAKS_OPEN, false)
        sectionExpanded[SEC_BROKER] = prefs.getBoolean(PREF_SEC_BROKER_OPEN, false)
        sectionExpanded[SEC_CONNECTION] = prefs.getBoolean(PREF_SEC_CONNECTION_OPEN, false)
    }

    private fun saveAccordionPrefs() {
        prefs.edit()
            .putBoolean(PREF_SEC_SHELL_OPEN, sectionExpanded[SEC_SHELL])
            .putBoolean(PREF_SEC_APPS_OPEN, sectionExpanded[SEC_APPS])
            .putBoolean(PREF_SEC_TWEAKS_OPEN, sectionExpanded[SEC_TWEAKS])
            .putBoolean(PREF_SEC_BROKER_OPEN, sectionExpanded[SEC_BROKER])
            .putBoolean(PREF_SEC_CONNECTION_OPEN, sectionExpanded[SEC_CONNECTION])
            .apply()
    }

    private fun toggleAccordionSection(idx: Int) {
        if (idx !in sectionExpanded.indices) return
        val next = !sectionExpanded[idx]
        sectionExpanded[idx] = next
        if (next) activeMode = idx
        saveAccordionPrefs()
        updateAccordionVisibility()
        if (next && idx == SEC_APPS && isAdbConnected() && loadedApps.isEmpty() && !isAppsLoading) {
            loadInstalledApps()
        }
        if (next && idx == SEC_BROKER) {
            refreshBrokerSection()
        }
        applyTheme(isDark)
    }

    private fun updateAccordionVisibility() {
        if (!uiBuilt) return
        accordionBodies.forEachIndexed { idx, body ->
            val open = sectionExpanded.getOrElse(idx) { false }
            body.visibility = if (open) View.VISIBLE else View.GONE
            accordionChevrons.getOrNull(idx)?.text = if (open) "▾" else "▸"
            // Divider index 0..N includes header dividers; match exact card child divider
            val card = accordionCards.getOrNull(idx)
            if (card != null && card.childCount > 1) {
                card.getChildAt(1)?.visibility = if (open) View.VISIBLE else View.GONE
            }
        }
    }

    private fun updateAccordionBadges() {
        if (!uiBuilt || accordionBadges.size < 5) return
        val connected = isAdbConnected()
        val bridgeOn = termuxBridge?.isRunning() == true
        accordionBadges[SEC_SHELL].text = if (connected) "UID 2000" else "Sandbox"
        accordionBadges[SEC_APPS].text = when {
            loadedApps.isNotEmpty() -> "${loadedApps.size} apps"
            connected -> "UID 2000"
            else -> "Native"
        }
        accordionBadges[SEC_TWEAKS].text = if (connected) "UID 2000" else "Dual"
        accordionBadges[SEC_BROKER].text = if (bridgeOn) "Bridge ON" else "Bridge OFF"
        accordionBadges[SEC_CONNECTION].text = when {
            !isAdbSupported() -> "API <31"
            connected -> "UID 2000"
            isAdbPaired() -> "Paired"
            else -> "Unpaired"
        }
    }

    private fun expandAndScrollToSection(sectionIdx: Int) {
        if (!uiBuilt || sectionIdx !in sectionExpanded.indices) return
        sectionExpanded[sectionIdx] = true
        activeMode = sectionIdx
        saveAccordionPrefs()
        updateAccordionVisibility()
        if (sectionIdx == SEC_APPS && isAdbConnected() && loadedApps.isEmpty() && !isAppsLoading) {
            loadInstalledApps()
        }
        if (sectionIdx == SEC_BROKER) {
            refreshBrokerSection()
        }
        applyTheme(isDark)
        val targetCard = accordionCards.getOrNull(sectionIdx) ?: return
        targetCard.post {
            var p: View? = hostContainer.parent as? View
            while (p != null && p !is ScrollView) {
                p = p.parent as? View
            }
            (p as? ScrollView)?.smoothScrollTo(0, targetCard.top)
        }
    }

    private fun ensureTermuxBridge(): TermuxHttpBridge {
        return termuxBridge ?: TermuxHttpBridge(activity.applicationContext) { transportClient }
            .also { termuxBridge = it }
    }

    private fun buildBrokerCard(card: LinearLayout) {
        val title = TextView(activity).apply {
            text = "App Broker, Termux CLI & Audit"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(null, Typeface.BOLD)
        }
        themedPrimaryTexts.add(title)
        card.addView(title)

        tvBrokerAuthority = TextView(activity).apply {
            text = "Authority: ${activity.packageName}.broker  •  UID + cert SHA-256 pinned"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(0, dp(4), 0, dp(10))
        }
        themedMutedTexts.add(tvBrokerAuthority)
        card.addView(tvBrokerAuthority)

        // 1) Authorized Apps section
        val authBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        themedSubCards.add(authBox)
        authBox.addView(TextView(activity).apply {
            text = "Authorized Apps"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTypeface(null, Typeface.BOLD)
            themedPrimaryTexts.add(this)
        })
        authBox.addView(TextView(activity).apply {
            text = "Unapproved callers return PENDING_APPROVAL without blocking Binder threads. UID or signing-cert changes auto-revoke."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(2), 0, dp(8))
            themedMutedTexts.add(this)
        })
        val authActions = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        btnRefreshAuthorized = Button(activity).apply {
            isAllCaps = false
            text = "Refresh"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { refreshBrokerSection() }
        }
        btnRevokeAllClients = Button(activity).apply {
            isAllCaps = false
            text = "Revoke All"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener {
                showConfirmDialog(
                    title = "Revoke All Clients?",
                    message = "Removes every pinned client app approval from broker_registry/authorized_apps.json.",
                    confirmLabel = "Revoke All",
                    danger = true
                ) {
                    BrokerAuthRegistry.revokeAll(activity.applicationContext)
                    refreshBrokerSection()
                }
            }
        }
        themedSecondaryButtons.add(btnRefreshAuthorized)
        themedSecondaryButtons.add(btnRevokeAllClients)
        authActions.addView(btnRefreshAuthorized, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        authActions.addView(btnRevokeAllClients, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        authBox.addView(authActions, matchWrap(bottom = dp(8)))
        authorizedAppsContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        authBox.addView(authorizedAppsContainer, matchWrap())
        card.addView(authBox, matchWrap(bottom = dp(10)))

        // 2) Termux Loopback HTTP Bridge (OFF by default)
        val termuxBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        themedSubCards.add(termuxBox)
        val tHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tHeader.addView(TextView(activity).apply {
            text = "Termux Loopback Bridge (127.0.0.1)"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTypeface(null, Typeface.BOLD)
            themedPrimaryTexts.add(this)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        switchTermuxBridge = Switch(activity).apply {
            isChecked = false
            minHeight = dp(48)
            minWidth = dp(48)
            setOnCheckedChangeListener { _, enabled ->
                if (enabled) {
                    val port = runCatching { ensureTermuxBridge().start() }.getOrDefault(0)
                    if (port > 0) {
                        tvTermuxStatus.text = "Listening: http://127.0.0.1:$port/exec (Bearer required)"
                    } else {
                        isChecked = false
                        tvTermuxStatus.text = "Failed to bind loopback socket."
                    }
                } else {
                    termuxBridge?.stop()
                    tvTermuxStatus.text = "OFF (loopback bridge stopped)"
                }
                updateAccordionBadges()
                applyAccordionThemes(
                    isDark,
                    if (isDark) "#0E0E12" else "#FFFFFF",
                    if (isDark) "#1E1E26" else "#E2E8F0",
                    Color.parseColor(if (isDark) "#F2F2F5" else "#0F172A"),
                    Color.parseColor(if (isDark) "#8A8A98" else "#475569"),
                    Color.parseColor(if (isDark) "#00E5FF" else "#0284C7")
                )
            }
        }
        tHeader.addView(switchTermuxBridge)
        termuxBox.addView(tHeader)
        tvTermuxStatus = TextView(activity).apply {
            text = "OFF (opt-in only; binds strictly to 127.0.0.1 with Host + Bearer guards)"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(0, dp(2), 0, dp(8))
            themedMutedTexts.add(this)
        }
        termuxBox.addView(tvTermuxStatus)

        btnPreviewTermuxScript = Button(activity).apply {
            isAllCaps = false
            text = "Preview ferrite-adb Script"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { showTermuxScriptPreviewDialog() }
        }
        themedSecondaryButtons.add(btnPreviewTermuxScript)
        termuxBox.addView(btnPreviewTermuxScript, matchWrap(bottom = dp(6)))

        val tRow1 = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        btnCopyTermuxScript = Button(activity).apply {
            isAllCaps = false
            text = "Copy ferrite-adb"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener {
                val port = termuxBridge?.activePort?.takeIf { it > 0 } ?: TermuxHttpBridge.DEFAULT_PORT
                val token = BrokerAuthRegistry.getOrCreateTermuxToken(activity.applicationContext)
                val script = TermuxHttpBridge.buildTermuxHelperScript(port, token)
                val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("ferrite-adb", script))
                Toast.makeText(activity, "Copied ferrite-adb script", Toast.LENGTH_SHORT).show()
            }
        }
        btnSaveTermuxScript = Button(activity).apply {
            isAllCaps = false
            text = "Save ferrite-adb"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { saveTermuxHelperScript() }
        }
        themedSecondaryButtons.add(btnCopyTermuxScript)
        themedSecondaryButtons.add(btnSaveTermuxScript)
        tRow1.addView(btnCopyTermuxScript, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        tRow1.addView(btnSaveTermuxScript, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        termuxBox.addView(tRow1, matchWrap(bottom = dp(6)))

        val tRow2 = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        btnRotateTermuxToken = Button(activity).apply {
            isAllCaps = false
            text = "Rotate Token"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener {
                BrokerAuthRegistry.rotateTermuxToken(activity.applicationContext)
                Toast.makeText(activity, "Rotated Bearer token — update ferrite-adb", Toast.LENGTH_SHORT).show()
                refreshBrokerSection()
            }
        }
        btnStopTermuxBridge = Button(activity).apply {
            isAllCaps = false
            text = "Stop Bridge"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener {
                termuxBridge?.stop()
                switchTermuxBridge.isChecked = false
                tvTermuxStatus.text = "OFF (loopback bridge stopped)"
                updateAccordionBadges()
            }
        }
        themedSecondaryButtons.add(btnRotateTermuxToken)
        themedSecondaryButtons.add(btnStopTermuxBridge)
        tRow2.addView(btnRotateTermuxToken, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        tRow2.addView(btnStopTermuxBridge, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        termuxBox.addView(tRow2, matchWrap())
        card.addView(termuxBox, matchWrap(bottom = dp(10)))

        // 3) Audit Log (100-entry redacted ring buffer)
        val auditBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        themedSubCards.add(auditBox)
        auditBox.addView(TextView(activity).apply {
            text = "Audit Log (last 100 calls, redacted)"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTypeface(null, Typeface.BOLD)
            themedPrimaryTexts.add(this)
        })
        val auditRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, dp(8))
        }
        btnRefreshAudit = Button(activity).apply {
            isAllCaps = false
            text = "Refresh"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { refreshBrokerSection() }
        }
        btnClearAudit = Button(activity).apply {
            isAllCaps = false
            text = "Clear Log"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener {
                BrokerAuthRegistry.clearAuditLog()
                refreshBrokerSection()
            }
        }
        themedSecondaryButtons.add(btnRefreshAudit)
        themedSecondaryButtons.add(btnClearAudit)
        auditRow.addView(btnRefreshAudit, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        auditRow.addView(btnClearAudit, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        auditBox.addView(auditRow, matchWrap())
        auditLogContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        auditBox.addView(auditLogContainer, matchWrap())
        card.addView(auditBox)
    }

    private fun showTermuxScriptPreviewDialog() {
        val port = termuxBridge?.activePort?.takeIf { it > 0 } ?: TermuxHttpBridge.DEFAULT_PORT
        val token = BrokerAuthRegistry.getOrCreateTermuxToken(activity.applicationContext)
        val script = TermuxHttpBridge.buildTermuxHelperScript(port, token)
        val dialog = createThemedDialog("ferrite-adb Helper Script")
        val body = dialog.findViewById<LinearLayout>(DIALOG_BODY_ID)
        body.addView(
            makeDialogMutedText("Loopback curl wrapper (127.0.0.1:$port). Keep the Bearer token private."),
            matchWrap(bottom = dp(8))
        )
        val hScroll = HorizontalScrollView(activity).apply {
            background = makeRoundedBg(if (isDark) "#121217" else "#F8FAFC", if (isDark) "#262D40" else "#CBD5E1", 10f)
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        val tv = TextView(activity).apply {
            text = script
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setTextColor(Color.parseColor(if (isDark) "#C7F9CC" else "#0F172A"))
            setTextIsSelectable(true)
        }
        hScroll.addView(tv)
        body.addView(hScroll, matchWrap(bottom = dp(10)))
        val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val btnClose = makeDialogButton("Close", primary = false) { dialog.dismiss() }
        val btnCopy = makeDialogButton("Copy", primary = true) {
            val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("ferrite-adb", script))
            Toast.makeText(activity, "Copied ferrite-adb script", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
        }
        row.addView(btnClose, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(6) })
        row.addView(btnCopy, LinearLayout.LayoutParams(0, dp(48), 1f))
        body.addView(row, matchWrap())
        showTrackedDialog(dialog)
    }

    private fun saveTermuxHelperScript() {
        val port = termuxBridge?.activePort?.takeIf { it > 0 } ?: TermuxHttpBridge.DEFAULT_PORT
        val token = BrokerAuthRegistry.getOrCreateTermuxToken(activity.applicationContext)
        val script = TermuxHttpBridge.buildTermuxHelperScript(port, token)
        ioExecutor.execute {
            val hasAllFiles = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)
            } else true
            val dir = if (hasAllFiles) {
                File(LocalAdbEngine.INTERNAL_STORAGE_ROOT, "Download/Ferrite_APKs")
            } else {
                File(activity.filesDir, "zarchive_workspace/Ferrite_APKs")
            }.apply { mkdirs() }
            val outFile = File(dir, "ferrite-adb")
            val ok = runCatching {
                outFile.writeText(script, Charsets.UTF_8)
                outFile.setExecutable(true, false)
                if (hasAllFiles) {
                    MediaScannerConnection.scanFile(activity.applicationContext, arrayOf(outFile.absolutePath), null, null)
                }
            }.isSuccess
            mainHandler.post {
                if (!isDetached.get()) {
                    tvTermuxStatus.text = if (ok) "Saved ${outFile.absolutePath}" else "Failed to save ferrite-adb script."
                }
            }
        }
    }

    private fun refreshBrokerSection() {
        if (!uiBuilt || isDetached.get()) return
        val textPrimary = Color.parseColor(if (isDark) "#F2F2F5" else "#0F172A")
        val textMuted = Color.parseColor(if (isDark) "#8A8A98" else "#475569")

        val bridgePort = termuxBridge?.takeIf { it.isRunning() }?.activePort ?: 0
        if (bridgePort > 0) {
            tvTermuxStatus.text = "Listening: http://127.0.0.1:$bridgePort/exec (Bearer required)"
        }

        authorizedAppsContainer.removeAllViews()
        val apps = BrokerAuthRegistry.getAuthorizedApps(activity.applicationContext)
        if (apps.isEmpty()) {
            authorizedAppsContainer.addView(TextView(activity).apply {
                text = "No client apps have requested broker access yet."
                setTextColor(textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            })
        } else {
            apps.forEach { rec ->
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    background = makeRoundedBg(if (isDark) "#121217" else "#FFFFFF", if (rec.certMismatch) "#F59E0B" else if (isDark) "#23232E" else "#CBD5E1", 10f)
                }
                val badge = if (rec.certMismatch) "  •  CERT MISMATCH" else ""
                row.addView(TextView(activity).apply {
                    text = "${rec.packageName} [${rec.decision.name}]$badge"
                    setTextColor(if (rec.certMismatch) Color.parseColor("#F59E0B") else textPrimary)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                })
                row.addView(TextView(activity).apply {
                    text = "UID ${rec.uid}  •  SHA256 ${rec.signingCertSha256.take(12)}…"
                    setTextColor(textMuted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    typeface = Typeface.MONOSPACE
                    fontFeatureSettings = "tnum"
                    setPadding(0, dp(2), 0, dp(6))
                })
                val btns = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                val bAllow = makeAppActionButton("Allow", enabled = true, danger = false) {
                    BrokerAuthRegistry.setClientDecision(activity.applicationContext, rec.packageName, BrokerAuthRegistry.ClientDecision.ALLOW)
                    refreshBrokerSection()
                }
                val bDeny = makeAppActionButton("Deny", enabled = true, danger = false) {
                    BrokerAuthRegistry.setClientDecision(activity.applicationContext, rec.packageName, BrokerAuthRegistry.ClientDecision.DENY)
                    refreshBrokerSection()
                }
                val bRevoke = makeAppActionButton("Revoke", enabled = true, danger = true) {
                    BrokerAuthRegistry.revokeClient(activity.applicationContext, rec.packageName)
                    refreshBrokerSection()
                }
                btns.addView(bAllow, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) })
                btns.addView(bDeny, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) })
                btns.addView(bRevoke, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(btns)
                authorizedAppsContainer.addView(row, matchWrap(bottom = dp(6)))
            }
        }

        auditLogContainer.removeAllViews()
        val entries = BrokerAuthRegistry.getAuditSnapshot()
        if (entries.isEmpty()) {
            auditLogContainer.addView(TextView(activity).apply {
                text = "Audit log is empty."
                setTextColor(textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            })
        } else {
            val sdf = java.text.SimpleDateFormat("HH:mm:ss", Locale.US)
            entries.take(40).forEach { e ->
                auditLogContainer.addView(TextView(activity).apply {
                    text = "${sdf.format(java.util.Date(e.timestampMs))}  [${e.status}/rc=${e.exitCode}]  ${e.caller}\n${e.commandSnippet}"
                    setTextColor(textMuted)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                    typeface = Typeface.MONOSPACE
                    fontFeatureSettings = "tnum"
                    setPadding(0, dp(4), 0, dp(4))
                })
            }
        }
    }

    private fun buildTweaksCard(card: LinearLayout) {
        val title = TextView(activity).apply {
            text = "Power Tweaks (UID 2000)"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(null, Typeface.BOLD)
        }
        themedPrimaryTexts.add(title)
        card.addView(title)

        val sub = TextView(activity).apply {
            text = "One-tap shell tweaks over Detached Daemon or Wireless ADB. Display DPI includes a mandatory 10-second auto-revert countdown."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(4), 0, dp(10))
        }
        themedMutedTexts.add(sub)
        card.addView(sub)

        // 1) Dual-Mode Cache Cleaner shortcut
        val cleanerBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        themedSubCards.add(cleanerBox)
        cleanerBox.addView(TextView(activity).apply {
            text = "Per-App Cache Cleaner"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTypeface(null, Typeface.BOLD)
            themedPrimaryTexts.add(this)
        })
        cleanerBox.addView(TextView(activity).apply {
            text = "UID 2000 Fast Mode (pm trim-caches + optional external cache) or zero-ADB Accessibility Auto-Clean with safety denylist."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(2), 0, dp(8))
            themedMutedTexts.add(this)
        })
        btnTweaksCacheCleaner = Button(activity).apply {
            isAllCaps = false
            text = "Open Cache Cleaner"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { openCacheCleanerSheet() }
        }
        cleanerBox.addView(btnTweaksCacheCleaner, matchWrap())
        card.addView(cleanerBox, matchWrap(bottom = dp(10)))

        // 2) Phantom Process Killer toggle
        val phantomBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        themedSubCards.add(phantomBox)
        phantomBox.addView(TextView(activity).apply {
            text = "Phantom Process Killer"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTypeface(null, Typeface.BOLD)
            themedPrimaryTexts.add(this)
        })
        tvPhantomStatus = TextView(activity).apply {
            text = "Prevents Android 12+ from killing background child processes (useful for Termux/local tools)."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(2), 0, dp(8))
            themedMutedTexts.add(this)
        }
        phantomBox.addView(tvPhantomStatus)
        val phantomRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        btnPhantomDisable = Button(activity).apply {
            isAllCaps = false
            text = "Disable Killer"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { applyPhantomProcessTweak(disableKiller = true) }
        }
        btnPhantomRestore = Button(activity).apply {
            isAllCaps = false
            text = "Restore Default"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { applyPhantomProcessTweak(disableKiller = false) }
        }
        themedSecondaryButtons.add(btnPhantomRestore)
        phantomRow.addView(btnPhantomDisable, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        phantomRow.addView(btnPhantomRestore, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        phantomBox.addView(phantomRow, matchWrap())
        card.addView(phantomBox, matchWrap(bottom = dp(10)))

        // 3) Installed APK Extractor (.apks)
        val extractBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        themedSubCards.add(extractBox)
        extractBox.addView(TextView(activity).apply {
            text = "Installed APK Extractor (.apks)"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTypeface(null, Typeface.BOLD)
            themedPrimaryTexts.add(this)
        })
        tvExtractStatus = TextView(activity).apply {
            text = "Bundles base + split APKs via pm path into Download/Ferrite_APKs/ (app workspace fallback if storage access denied)."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(2), 0, dp(8))
            themedMutedTexts.add(this)
        }
        extractBox.addView(tvExtractStatus)
        btnExtractApk = Button(activity).apply {
            isAllCaps = false
            text = "Extract APK / Splits…"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { showExtractApkPickerDialog() }
        }
        extractBox.addView(btnExtractApk, matchWrap())
        card.addView(extractBox, matchWrap(bottom = dp(10)))

        // 4) Animation Scales (0.5x | 1x | Off)
        val animBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        themedSubCards.add(animBox)
        animBox.addView(TextView(activity).apply {
            text = "Animation Scales"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTypeface(null, Typeface.BOLD)
            themedPrimaryTexts.add(this)
        })
        tvAnimStatus = TextView(activity).apply {
            text = "Sets window, transition, and animator duration scales from strict allowlist {0, 0.5, 1}."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(2), 0, dp(8))
            themedMutedTexts.add(this)
        }
        animBox.addView(tvAnimStatus)
        animScaleScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            tag = "storage_interactive_horizontal"
        }
        val animRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("0.5x" to "0.5", "1x" to "1", "Off (0x)" to "0").forEachIndexed { idx, (label, scaleVal) ->
            val btn = Button(activity).apply {
                isAllCaps = false
                text = label
                tag = scaleVal
                minWidth = dp(92)
                minHeight = dp(48)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                setOnClickListener { applyAnimationScaleTweak(scaleVal) }
            }
            animScaleButtons.add(btn)
            animRow.addView(btn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                if (idx < 2) marginEnd = dp(8)
            })
        }
        animScaleScroll.addView(animRow)
        animBox.addView(animScaleScroll, matchWrap())
        card.addView(animBox, matchWrap(bottom = dp(10)))

        // 5) Display DPI Override with mandatory 10-second auto-revert
        val dpiBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        themedSubCards.add(dpiBox)
        dpiBox.addView(TextView(activity).apply {
            text = "Display DPI Override (120–960)"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTypeface(null, Typeface.BOLD)
            themedPrimaryTexts.add(this)
        })
        tvDpiStatus = TextView(activity).apply {
            text = "Clamped strictly to 120..960 DPI. Auto-reverts after 10 seconds unless you tap Keep Changes."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(0, dp(2), 0, dp(8))
            themedMutedTexts.add(this)
        }
        dpiBox.addView(tvDpiStatus)
        val dpiRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        etDpiInput = EditText(activity).apply {
            hint = "e.g. 411"
            inputType = InputType.TYPE_CLASS_NUMBER
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        btnApplyDpi = Button(activity).apply {
            isAllCaps = false
            text = "Apply"
            minWidth = dp(76)
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { applyDisplayDpiWithCountdown() }
        }
        btnResetDpi = Button(activity).apply {
            isAllCaps = false
            text = "Reset"
            minWidth = dp(72)
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setOnClickListener { resetDisplayDpi() }
        }
        themedSecondaryButtons.add(btnResetDpi)
        dpiRow.addView(etDpiInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f).apply { marginEnd = dp(6) })
        dpiRow.addView(btnApplyDpi, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) })
        dpiRow.addView(btnResetDpi, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        dpiBox.addView(dpiRow, matchWrap())
        card.addView(dpiBox, matchWrap(bottom = dp(10)))

        // 6) Opt-in AI Agent UID 2000 Turbo toggle (default OFF)
        val turboBox = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        themedSubCards.add(turboBox)
        val turboTextCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        turboTextCol.addView(TextView(activity).apply {
            text = "AI Agent UID 2000 Turbo"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTypeface(null, Typeface.BOLD)
            themedPrimaryTexts.add(this)
        })
        turboTextCol.addView(TextView(activity).apply {
            text = "Opt-in fast screencap, dumpsys top app & coordinate tap fallback. Falls back automatically when off."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            themedMutedTexts.add(this)
        })
        turboBox.addView(turboTextCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        val switchAgentTurbo = Switch(activity).apply {
            isChecked = prefs.getBoolean(AgentTurboBackend.KEY_AGENT_TURBO_ENABLED, false)
            minHeight = dp(48)
            minWidth = dp(48)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean(AgentTurboBackend.KEY_AGENT_TURBO_ENABLED, checked).apply()
            }
        }
        turboBox.addView(switchAgentTurbo)
        card.addView(turboBox)
    }

    private fun applyPhantomProcessTweak(disableKiller: Boolean) {
        val engine = transportClient
        if (engine == null || !engine.isConnected()) {
            Toast.makeText(activity, "Connect UID 2000 engine first", Toast.LENGTH_SHORT).show()
            return
        }
        val cmds = buildPhantomProcessCommands(disableKiller)
        tvPhantomStatus.text = if (disableKiller) "Applying Phantom Process Killer bypass…" else "Restoring default Phantom Process Killer…"
        ioExecutor.execute {
            var lastErr = ""
            var okCount = 0
            for (cmd in cmds) {
                val r = engine.executeShellV2(cmd, timeoutMs = 10_000L)
                if (r.exitCode == 0) okCount++ else lastErr = r.stderr.ifBlank { r.errorMessage ?: "exit ${r.exitCode}" }
            }
            mainHandler.post {
                if (isDetached.get()) return@post
                tvPhantomStatus.text = if (okCount == cmds.size) {
                    if (disableKiller) "Disabled: max_phantom_processes=2147483647, monitor=false."
                    else "Restored Android default phantom process policy."
                } else {
                    "Partial result ($okCount/${cmds.size}): $lastErr"
                }
            }
        }
    }

    private fun applyAnimationScaleTweak(scale: String) {
        val cmds = buildAnimationScaleCommands(scale) ?: return
        val engine = transportClient
        if (engine == null || !engine.isConnected()) {
            Toast.makeText(activity, "Connect UID 2000 engine first", Toast.LENGTH_SHORT).show()
            return
        }
        tvAnimStatus.text = "Applying animation scale ${scale}x…"
        ioExecutor.execute {
            var okCount = 0
            var err = ""
            for (cmd in cmds) {
                val r = engine.executeShellV2(cmd, timeoutMs = 10_000L)
                if (r.exitCode == 0) okCount++ else err = r.stderr.ifBlank { r.errorMessage ?: "exit ${r.exitCode}" }
            }
            mainHandler.post {
                if (isDetached.get()) return@post
                if (okCount == cmds.size) {
                    activeAnimScale = scale
                    tvAnimStatus.text = "Applied window, transition & animator scales = ${scale}x."
                    applyTheme(isDark)
                } else {
                    tvAnimStatus.text = "Failed ($okCount/${cmds.size}): $err"
                }
            }
        }
    }

    private fun applyDisplayDpiWithCountdown() {
        val engine = transportClient
        if (engine == null || !engine.isConnected()) {
            Toast.makeText(activity, "Connect UID 2000 engine first", Toast.LENGTH_SHORT).show()
            return
        }
        val rawText = etDpiInput.text?.toString()?.trim().orEmpty()
        val parsedInput = rawText.toIntOrNull()
        if (parsedInput == null) {
            tvDpiStatus.text = "Enter a valid numeric DPI between 120 and 960."
            return
        }
        val targetDpi = clampDpi(parsedInput)
        etDpiInput.setText(targetDpi.toString())
        tvDpiStatus.text = "Reading current wm density…"

        ioExecutor.execute {
            val curRes = engine.executeShellV2("wm density", timeoutMs = 8_000L)
            val parsedDensity = parseWmDensityOutput(curRes.stdout)
            val priorOverride = parsedDensity?.overrideDensity
            val applyRes = engine.executeShellV2("wm density $targetDpi", timeoutMs = 8_000L)
            mainHandler.post {
                if (isDetached.get()) {
                    if (applyRes.exitCode == 0) {
                        val revertCmd = buildDpiRevertCommand(priorOverride)
                        runCatching { engine.executeShellV2(revertCmd, timeoutMs = 5_000L) }
                    }
                    return@post
                }
                if (applyRes.exitCode != 0) {
                    tvDpiStatus.text = "Failed: ${applyRes.stderr.ifBlank { applyRes.errorMessage ?: "exit ${applyRes.exitCode}" }}"
                    return@post
                }
                dpiPriorOverride = priorOverride
                dpiRevertPending.set(true)
                showDpiRevertCountdownDialog(targetDpi, priorOverride)
            }
        }
    }

    private fun resetDisplayDpi() {
        val engine = transportClient
        if (engine == null || !engine.isConnected()) {
            Toast.makeText(activity, "Connect UID 2000 engine first", Toast.LENGTH_SHORT).show()
            return
        }
        tvDpiStatus.text = "Resetting display density to physical default…"
        ioExecutor.execute {
            val r = engine.executeShellV2("wm density reset", timeoutMs = 8_000L)
            mainHandler.post {
                if (isDetached.get()) return@post
                tvDpiStatus.text = if (r.exitCode == 0) "Display density reset to physical default."
                else "Reset failed: ${r.stderr.ifBlank { r.errorMessage ?: "exit ${r.exitCode}" }}"
            }
        }
    }

    private fun showDpiRevertCountdownDialog(appliedDpi: Int, priorOverride: Int?) {
        dpiCountdownDialog?.let { if (it.isShowing) runCatching { it.dismiss() } }
        var remaining = DPI_REVERT_SECONDS
        val dialog = Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setCancelable(false)
            setCanceledOnTouchOutside(false)
        }
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
            background = makeRoundedBg(if (isDark) "#0E0E12" else "#FFFFFF", "#F59E0B", 16f)
        }
        root.addView(TextView(activity).apply {
            text = "Keep Display DPI $appliedDpi?"
            setTextColor(Color.parseColor(if (isDark) "#F2F2F5" else "#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(null, Typeface.BOLD)
        })
        val tvCount = TextView(activity).apply {
            text = "Auto-reverting in ${remaining}s to protect screen usability."
            setTextColor(Color.parseColor(if (isDark) "#FCD34D" else "#92400E"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(0, dp(8), 0, dp(14))
        }
        root.addView(tvCount)

        val btnRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val btnRevert = makeDialogButton("Revert Now", primary = false, danger = true) {
            triggerDpiRevertNow(priorOverride)
            runCatching { dialog.dismiss() }
        }
        val btnKeep = makeDialogButton("Keep Changes", primary = true, danger = false) {
            dpiRevertPending.set(false)
            dpiRevertRunnable?.let { mainHandler.removeCallbacks(it) }
            dpiRevertRunnable = null
            tvDpiStatus.text = "Kept custom DPI: $appliedDpi (tap Reset anytime)."
            runCatching { dialog.dismiss() }
        }
        btnRow.addView(btnRevert, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        btnRow.addView(btnKeep, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(btnRow, matchWrap())

        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout((activity.resources.displayMetrics.widthPixels * 0.9f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        dialog.setOnDismissListener {
            dpiRevertRunnable?.let { mainHandler.removeCallbacks(it) }
            dpiRevertRunnable = null
            if (dpiCountdownDialog === dialog) dpiCountdownDialog = null
            activeDialogs.remove(dialog)
            if (dpiRevertPending.getAndSet(false)) {
                triggerDpiRevertNow(priorOverride)
            }
        }
        dpiCountdownDialog = dialog
        activeDialogs.add(dialog)

        val tick = object : Runnable {
            override fun run() {
                if (!dpiRevertPending.get() || isDetached.get()) return
                remaining--
                if (remaining <= 0) {
                    if (dpiRevertPending.getAndSet(false)) {
                        triggerDpiRevertNow(priorOverride)
                    }
                    runCatching { if (dialog.isShowing) dialog.dismiss() }
                } else {
                    tvCount.text = "Auto-reverting in ${remaining}s to protect screen usability."
                    mainHandler.postDelayed(this, 1000L)
                }
            }
        }
        dpiRevertRunnable = tick
        runCatching { dialog.show() }
        mainHandler.postDelayed(tick, 1000L)
    }

    private fun triggerDpiRevertNow(priorOverride: Int?) {
        dpiRevertPending.set(false)
        dpiRevertRunnable?.let { mainHandler.removeCallbacks(it) }
        dpiRevertRunnable = null
        val engine = transportClient ?: return
        val cmd = buildDpiRevertCommand(priorOverride)
        val exec = ioExecutor
        if (exec.isShutdown) {
            Thread { runCatching { engine.executeShellV2(cmd, timeoutMs = 5_000L) } }.start()
            return
        }
        exec.execute {
            val r = runCatching { engine.executeShellV2(cmd, timeoutMs = 8_000L) }.getOrNull()
            mainHandler.post {
                if (!isDetached.get()) {
                    tvDpiStatus.text = if (r?.exitCode == 0) {
                        if (priorOverride != null) "Reverted DPI to $priorOverride." else "Reverted DPI to physical default."
                    } else {
                        "Attempted DPI revert — verify display settings."
                    }
                }
            }
        }
    }

    private fun cancelAndRevertPendingDpiIfNeeded() {
        dpiRevertRunnable?.let { mainHandler.removeCallbacks(it) }
        dpiRevertRunnable = null
        val shouldRevert = dpiRevertPending.getAndSet(false)
        val prior = dpiPriorOverride
        runCatching { if (dpiCountdownDialog?.isShowing == true) dpiCountdownDialog?.dismiss() }
        dpiCountdownDialog = null
        if (shouldRevert) {
            val engine = transportClient ?: return
            val cmd = buildDpiRevertCommand(prior)
            Thread { runCatching { engine.executeShellV2(cmd, timeoutMs = 5_000L) } }.start()
        }
    }

    private fun showExtractApkPickerDialog() {
        val engine = transportClient
        if (engine == null || !engine.isConnected()) {
            Toast.makeText(activity, "Connect UID 2000 engine first", Toast.LENGTH_SHORT).show()
            return
        }
        val pm = activity.packageManager
        val launchIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching { FerritePlatformCompat.queryIntentActivitiesCompat(pm, launchIntent, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY.toLong()) }.getOrDefault(emptyList())
        val appMap = LinkedHashMap<String, Pair<String, String>>()
        for (ri in resolved) {
            val pkg = ri.activityInfo?.packageName?.trim().orEmpty()
            if (pkg.isEmpty() || !LocalAdbEngine.validatePackageName(pkg) || appMap.containsKey(pkg)) continue
            val label = runCatching { ri.loadLabel(pm).toString() }.getOrDefault(pkg).ifBlank { pkg }
            val ver = runCatching { FerritePlatformCompat.getPackageInfoCompat(pm, pkg, 0L).versionName ?: "1.0" }.getOrDefault("1.0")
            appMap[pkg] = label to ver
        }
        // Include loaded ADB apps if available
        loadedApps.forEach { entry ->
            if (!appMap.containsKey(entry.packageName) && LocalAdbEngine.validatePackageName(entry.packageName)) {
                val ver = runCatching { FerritePlatformCompat.getPackageInfoCompat(pm, entry.packageName, 0L).versionName ?: "1.0" }.getOrDefault("1.0")
                appMap[entry.packageName] = entry.label to ver
            }
        }
        val apps = appMap.entries.map { Triple(it.key, it.value.first, it.value.second) }
            .sortedBy { it.second.lowercase(Locale.ROOT) }
        if (apps.isEmpty()) {
            tvExtractStatus.text = "No apps found to extract."
            return
        }

        val dialog = Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setCancelable(true)
        }
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = makeRoundedBg(if (isDark) "#0E0E12" else "#FFFFFF", if (isDark) "#23232E" else "#CBD5E1", 16f)
        }
        root.addView(TextView(activity).apply {
            text = "Extract Installed App (.apks)"
            setTextColor(Color.parseColor(if (isDark) "#F2F2F5" else "#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(null, Typeface.BOLD)
        })
        val etSearch = EditText(activity).apply {
            hint = "Search app or package…"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.parseColor(if (isDark) "#F2F2F5" else "#0F172A"))
            setHintTextColor(Color.parseColor(if (isDark) "#8A8A98" else "#64748B"))
            background = makeRoundedBg(if (isDark) "#121217" else "#F8FAFC", if (isDark) "#262D40" else "#CBD5E1", 10f)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        root.addView(etSearch, matchWrap(top = dp(8), bottom = dp(8)))
        val listBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(300))
            addView(listBox)
        }
        root.addView(scroll)

        fun render(q: String) {
            listBox.removeAllViews()
            val query = q.trim().lowercase(Locale.ROOT)
            apps.filter { query.isEmpty() || it.second.lowercase(Locale.ROOT).contains(query) || it.first.lowercase(Locale.ROOT).contains(query) }
                .take(80)
                .forEach { (pkg, label, ver) ->
                    val b = Button(activity).apply {
                        isAllCaps = false
                        gravity = Gravity.START or Gravity.CENTER_VERTICAL
                        text = "$label (v$ver)\n$pkg"
                        minHeight = dp(48)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        setTextColor(Color.parseColor(if (isDark) "#F2F2F5" else "#0F172A"))
                        background = makeRoundedBg(if (isDark) "#16161D" else "#F1F5F9", if (isDark) "#262D40" else "#CBD5E1", 10f)
                        setPadding(dp(12), dp(8), dp(12), dp(8))
                        setOnClickListener {
                            dialog.dismiss()
                            extractInstalledAppApks(pkg, label, ver)
                        }
                    }
                    listBox.addView(b, matchWrap(bottom = dp(6)))
                }
        }
        render("")
        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) { render(s?.toString().orEmpty()) }
        })
        root.addView(makeDialogButton("Cancel", primary = false) { dialog.dismiss() }, matchWrap(top = dp(8)))
        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout((activity.resources.displayMetrics.widthPixels * 0.92f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        activeDialogs.add(dialog)
        dialog.setOnDismissListener { activeDialogs.remove(dialog) }
        runCatching { dialog.show() }
    }

    private fun extractInstalledAppApks(pkgName: String, label: String, versionName: String) {
        val engine = transportClient ?: return
        if (!LocalAdbEngine.validatePackageName(pkgName)) {
            tvExtractStatus.text = "Invalid package name rejected."
            return
        }
        if (!isExtractingApk.compareAndSet(false, true)) {
            Toast.makeText(activity, "An extraction is already running", Toast.LENGTH_SHORT).show()
            return
        }
        tvExtractStatus.text = "Querying pm path for $label…"
        ioExecutor.execute {
            val stageDir = File(activity.cacheDir, "ferrite_apks_stage_${System.nanoTime()}").apply { mkdirs() }
            try {
                val res = engine.executeShellV2("pm path ${LocalAdbEngine.shellSingleQuote(pkgName)}", timeoutMs = 15_000L)
                val apkPaths = parsePmPathOutput(res.stdout)
                if (apkPaths.isEmpty()) {
                    mainHandler.post {
                        if (!isDetached.get()) tvExtractStatus.text = "No APK paths returned for $pkgName."
                    }
                    return@execute
                }
                val hasAllFiles = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)
                } else true
                val targetDir = if (hasAllFiles) {
                    File(LocalAdbEngine.INTERNAL_STORAGE_ROOT, "Download/Ferrite_APKs")
                } else {
                    File(activity.filesDir, "zarchive_workspace/Ferrite_APKs")
                }.apply { mkdirs() }
                val safeVer = versionName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "1" }
                val outFile = File(targetDir, "${pkgName}_v${safeVer}.apks")

                val sources = mutableListOf<PureArchiveEngine.ArchiveSourceItem>()
                for (remotePath in apkPaths) {
                    val fileName = remotePath.substringAfterLast('/')
                    val staged = File(stageDir, fileName)
                    val localFile = File(remotePath)
                    if (localFile.exists() && localFile.canRead()) {
                        FileInputStream(localFile).use { inp -> FileOutputStream(staged).use { out -> inp.copyTo(out, IO_BUFFER_BYTES) } }
                    } else {
                        var writeErr: Throwable? = null
                        val streamRes = FileOutputStream(staged).use { fos ->
                            engine.executeShellV2Raw(
                                command = "cat ${LocalAdbEngine.shellSingleQuote(remotePath)}",
                                stdinStream = null,
                                closeStdinWhenDone = true,
                                onStdout = { chunk ->
                                    if (writeErr == null) {
                                        try { fos.write(chunk) } catch (t: Throwable) { writeErr = t }
                                    }
                                },
                                onStderr = null,
                                timeoutMs = 120_000L
                            )
                        }
                        if (writeErr != null || streamRes.exitCode != 0) {
                            throw java.io.IOException("Failed reading $fileName (exit ${streamRes.exitCode})")
                        }
                    }
                    sources.add(
                        PureArchiveEngine.ArchiveSourceItem(
                            archivePath = fileName,
                            isDirectory = false,
                            sizeBytes = staged.length(),
                            lastModifiedMs = staged.lastModified(),
                            openStream = { FileInputStream(staged) }
                        )
                    )
                }

                val zipRes = FileOutputStream(outFile).use { fos ->
                    PureArchiveEngine.createZipEnhanced(
                        sources = sources,
                        outputStream = fos,
                        password = null,
                        useParallel = false,
                        stageDir = stageDir
                    )
                }
                if (!zipRes.success) {
                    throw java.io.IOException(zipRes.message.ifBlank { "Archive packaging failed" })
                }
                if (hasAllFiles) {
                    runCatching { MediaScannerConnection.scanFile(activity.applicationContext, arrayOf(outFile.absolutePath), null, null) }
                }
                mainHandler.post {
                    if (!isDetached.get()) {
                        tvExtractStatus.text = "Saved ${outFile.name} (${sources.size} APK part(s), ${formatBytes(outFile.length())}) to ${outFile.parentFile?.name}/"
                    }
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    if (!isDetached.get()) tvExtractStatus.text = "Extract failed: ${t.message ?: t.javaClass.simpleName}"
                }
            } finally {
                runCatching { stageDir.deleteRecursively() }
                isExtractingApk.set(false)
            }
        }
    }

    private fun loadCustomSnippets(): MutableList<Pair<String, String>> {
        val raw = prefs.getString(PREF_CUSTOM_SHELL_SNIPPETS, "[]") ?: "[]"
        val out = mutableListOf<Pair<String, String>>()
        runCatching {
            val arr = org.json.JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val lbl = obj.optString("label").trim()
                val cmd = obj.optString("cmd").trim()
                if (lbl.isNotEmpty() && cmd.isNotEmpty()) out.add(lbl to cmd)
            }
        }
        return out
    }

    private fun saveCustomSnippets(items: List<Pair<String, String>>) {
        val arr = org.json.JSONArray()
        items.take(20).forEach { (l, c) ->
            arr.put(org.json.JSONObject().apply {
                put("label", l)
                put("cmd", c)
            })
        }
        prefs.edit().putString(PREF_CUSTOM_SHELL_SNIPPETS, arr.toString()).apply()
    }

    private fun showSaveShellSnippetDialog() {
        val dialog = createThemedDialog("Save Shell Snippet")
        val body = dialog.findViewById<LinearLayout>(DIALOG_BODY_ID)
        val etLabel = makeDialogInput("Snippet label (e.g. Battery Stats)", "", InputType.TYPE_CLASS_TEXT)
        val etCmd = makeDialogInput("Shell command", etShellCommand.text?.toString().orEmpty(), InputType.TYPE_CLASS_TEXT)
        body.addView(etLabel, matchWrap(bottom = dp(8)))
        body.addView(etCmd, matchWrap(bottom = dp(12)))
        val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val btnCancel = makeDialogButton("Cancel", primary = false) { dialog.dismiss() }
        val btnSave = makeDialogButton("Save", primary = true) {
            val lbl = etLabel.text.toString().trim()
            val cmd = etCmd.text.toString().trim()
            if (lbl.isEmpty() || cmd.isEmpty()) {
                Toast.makeText(activity, "Enter both label and command", Toast.LENGTH_SHORT).show()
                return@makeDialogButton
            }
            val list = loadCustomSnippets().filterNot { it.first == lbl }.toMutableList()
            list.add(0, lbl to cmd)
            saveCustomSnippets(list)
            dialog.dismiss()
            rebuildShellPresets()
            applyTheme(isDark)
        }
        row.addView(btnCancel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        row.addView(btnSave, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        body.addView(row, matchWrap())
        showTrackedDialog(dialog)
    }

    private fun rebuildShellPresets() {
        if (!uiBuilt) return
        presetRow.removeAllViews()
        themedPresetButtons.clear()
        val builtIn = if (isAdbConnected()) {
            listOf(
                "id" to "id",
                "pm list -3" to "pm list packages -3",
                "df -h" to "df -h",
                "getprop" to "getprop ro.build.version.release",
                "ps ferrite" to "ps -A | grep ferrite",
                "Battery" to "dumpsys battery",
                "Logcat (50)" to "logcat -d -t 50"
            )
        } else {
            listOf(
                "id" to "id",
                "pm list -3" to "pm list packages -3",
                "df -h" to "df -h",
                "getprop" to "getprop ro.build.version.release",
                "ps ferrite" to "ps -A | grep ferrite",
                "Kernel" to "uname -a"
            )
        }
        val custom = loadCustomSnippets()
        val presets = custom + builtIn
        val customCount = custom.size
        presets.forEachIndexed { idx, (label, command) ->
            val isCustom = idx < customCount
            val chip = Button(activity).apply {
                isAllCaps = false
                text = if (isCustom) "★ $label" else label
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
                if (isCustom) {
                    setOnLongClickListener {
                        showConfirmDialog(
                            title = "Delete Snippet?",
                            message = "Remove custom snippet '$label'?",
                            confirmLabel = "Delete",
                            danger = true
                        ) {
                            saveCustomSnippets(loadCustomSnippets().filterNot { it.first == label })
                            rebuildShellPresets()
                            applyTheme(isDark)
                        }
                        true
                    }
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

    private fun onDaemonStartOrRestartClicked(isRestart: Boolean) {
        val engine = localAdbEngine ?: return
        val client = transportClient ?: return
        if (!daemonAutoStartInFlight.compareAndSet(false, true)) return
        val launchDaemonNow: () -> Unit = {
            if (client.isDetachedModeEnabled()) {
                lastAdbNotice = if (isRestart) "Restarting UID 2000 daemon…" else "Launching UID 2000 daemon…"
                updateAdbHeaderUi()
                client.startOrRestartDaemon(engine) { result ->
                    daemonAutoStartInFlight.set(false)
                    mainHandler.post {
                        if (isDetached.get()) return@post
                        result.onSuccess { st ->
                            lastAdbNotice = "Detached Daemon running (PID ${st.daemonPid})."
                            if (AdbPairingService.hasPostNotifications(activity)) {
                                runCatching { AdbPairingService.startKeepalive(activity, "Detached Daemon · UID 2000 · PID ${st.daemonPid}") }
                            }
                            Toast.makeText(activity, "Detached Daemon · UID 2000", Toast.LENGTH_SHORT).show()
                            refresh()
                            if (activeMode == MODE_APPS) loadInstalledApps()
                        }.onFailure { err ->
                            val adbSuffix = if (engine.isConnected()) "Wireless ADB still active" else "Wireless ADB disconnected"
                            lastAdbNotice = "Daemon launch failed: ${err.message ?: err.javaClass.simpleName} ($adbSuffix)."
                            refresh()
                        }
                    }
                }
            } else {
                daemonAutoStartInFlight.set(false)
                lastAdbNotice = "Wireless ADB · UID 2000 active."
                refresh()
                if (activeMode == MODE_APPS) loadInstalledApps()
            }
        }
        if (engine.isConnected()) {
            launchDaemonNow()
        } else {
            val portHint = discoveredConnectPort
            lastAdbNotice = if (portHint in 1..65535) "Connecting to discovered port $portHint…" else "Connecting Wireless ADB…"
            updateAdbHeaderUi()
            val cb: (LocalAdbEngine.ConnectResult) -> Unit = { res ->
                mainHandler.post {
                    if (isDetached.get()) {
                        daemonAutoStartInFlight.set(false)
                        return@post
                    }
                    when (res) {
                        is LocalAdbEngine.ConnectResult.Connected -> launchDaemonNow()
                        is LocalAdbEngine.ConnectResult.Error -> {
                            daemonAutoStartInFlight.set(false)
                            lastAdbNotice = res.message
                            refresh()
                        }
                    }
                }
            }
            if (portHint in 1..65535) {
                engine.connectManual(LocalAdbEngine.LOOPBACK_HOST, portHint, cb)
            } else {
                engine.connect(onResult = cb)
            }
        }
    }

    private fun onDaemonStopClicked() {
        val client = transportClient ?: return
        lastAdbNotice = "Stopping UID 2000 daemon…"
        updateAdbHeaderUi()
        client.stopDaemon(disconnectAdb = true) {
            mainHandler.post {
                if (isDetached.get()) return@post
                loadedApps = emptyList()
                renderAppsList()
                lastAdbNotice = "Stopped UID 2000 daemon and disconnected Wireless ADB."
                refresh()
            }
        }
    }

    private fun onConnectToggleClicked() {
        val engine = localAdbEngine ?: return
        if (engine.isConnected()) {
            engine.disconnect()
            if (transportClient?.isDaemonAlive() != true) {
                loadedApps = emptyList()
                renderAppsList()
            }
            lastAdbNotice = if (transportClient?.isDaemonAlive() == true) {
                "Wireless ADB disconnected (Detached Daemon still running)."
            } else {
                "Disconnected from Wireless Debugging."
            }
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
            transportClient?.stopDaemonBlocking(disconnectAdb = true)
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
        val engine = transportClient ?: return
        if (!engine.isConnected()) {
            tvAppsSummary.text = "Start UID 2000 above to manage installed apps."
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
            val sensitiveSet = setOf(
                android.Manifest.permission.CAMERA,
                android.Manifest.permission.RECORD_AUDIO,
                android.Manifest.permission.ACCESS_FINE_LOCATION,
                android.Manifest.permission.READ_SMS,
                android.Manifest.permission.READ_CONTACTS
            )
            var entries = pkgs.map { p ->
                var label = p
                var sensitiveCnt = 0
                var updatedMs = 0L
                var sizeKb = 0L
                runCatching {
                    val info = FerritePlatformCompat.getApplicationInfoCompat(pm, p, 0L)
                    label = pm.getApplicationLabel(info).toString()
                    val apkFile = File(info.sourceDir)
                    if (apkFile.exists()) sizeKb = apkFile.length() / 1024L
                }
                runCatching {
                    val pInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        pm.getPackageInfo(p, PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()))
                    } else {
                        @Suppress("DEPRECATION")
                        pm.getPackageInfo(p, PackageManager.GET_PERMISSIONS)
                    }
                    updatedMs = pInfo.lastUpdateTime
                    sensitiveCnt = pInfo.requestedPermissions?.count { it in sensitiveSet } ?: 0
                }
                AppEntry(
                    packageName = p,
                    label = label,
                    isFrozen = activeAppFilter == FILTER_FROZEN || frozenSet.contains(p),
                    isProtected = LocalAdbEngine.isProtectedSystemPackage(p, activity.packageName),
                    sensitivePermCount = sensitiveCnt,
                    lastUpdateTimeMs = updatedMs,
                    estimatedSizeKb = sizeKb
                )
            }
            entries = when (activeAppFilter) {
                FILTER_LARGE_CACHE -> entries.sortedByDescending { it.estimatedSizeKb }
                FILTER_RECENT -> entries.sortedByDescending { it.lastUpdateTimeMs }
                else -> entries.sortedBy { it.label.lowercase(Locale.ROOT) }
            }

            mainHandler.post {
                isAppsLoading = false
                btnRefreshApps.isEnabled = true
                if (isDetached.get()) return@post
                if (res.errorMessage != null || res.exitCode != 0) {
                    tvAppsSummary.text = "Failed to list apps: ${res.errorMessage ?: res.stderr.ifBlank { "exit ${res.exitCode}" }}"
                } else {
                    loadedApps = entries
                    renderAppsList()
                    updateAccordionBadges()
                    applyAccordionThemes(
                        isDark,
                        if (isDark) "#0E0E12" else "#FFFFFF",
                        if (isDark) "#1E1E26" else "#E2E8F0",
                        Color.parseColor(if (isDark) "#F2F2F5" else "#0F172A"),
                        Color.parseColor(if (isDark) "#8A8A98" else "#475569"),
                        Color.parseColor(if (isDark) "#00E5FF" else "#0284C7")
                    )
                }
            }
        }
    }

    private fun runBatchPackageAction(freeze: Boolean) {
        val targets = loadedApps.filter { it.packageName in selectedBatchPackages && !it.isProtected }
        if (targets.isEmpty()) {
            Toast.makeText(activity, "Select non-protected apps first", Toast.LENGTH_SHORT).show()
            return
        }
        val title = if (freeze) "Freeze ${targets.size} app(s)?" else "Force-stop ${targets.size} app(s)?"
        showConfirmDialog(
            title = title,
            message = "Batch action applies to ${targets.joinToString(", ") { it.label }.take(140)}.",
            confirmLabel = if (freeze) "Freeze All" else "Force Stop All",
            danger = freeze
        ) {
            val engine = transportClient ?: return@showConfirmDialog
            appsExecutor.execute {
                var okCount = 0
                targets.forEach { app ->
                    val cmd = if (freeze) "pm disable-user --user 0 ${LocalAdbEngine.shellSingleQuote(app.packageName)}" else "am force-stop ${LocalAdbEngine.shellSingleQuote(app.packageName)}"
                    val r = engine.executeShellV2(cmd, timeoutMs = 10_000L)
                    if (r.exitCode == 0) okCount++
                }
                mainHandler.post {
                    if (isDetached.get()) return@post
                    selectedBatchPackages.clear()
                    FerriteBannerHost.show(activity, "Batch completed: $okCount/${targets.size}", tone = FerriteBannerHost.Tone.SUCCESS, isDark = isDark)
                    loadInstalledApps()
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
            batchAppsRow.visibility = View.GONE
            tvAppsSummary.text = "Connect Wireless ADB above to manage installed apps."
            return
        }
        batchAppsRow.visibility = if (selectedBatchPackages.isNotEmpty()) View.VISIBLE else View.GONE
        btnBatchFreeze.text = "Freeze (${selectedBatchPackages.size})"
        btnBatchStop.text = "Stop (${selectedBatchPackages.size})"

        val filtered = if (appSearchQuery.isEmpty()) loadedApps else loadedApps.filter {
            it.label.lowercase(Locale.ROOT).contains(appSearchQuery) ||
                it.packageName.lowercase(Locale.ROOT).contains(appSearchQuery)
        }
        val filterName = when (activeAppFilter) {
            FILTER_SYSTEM -> "system"
            FILTER_FROZEN -> "frozen"
            FILTER_LARGE_CACHE -> "largest"
            FILTER_RECENT -> "recent"
            else -> "user"
        }
        tvAppsSummary.text = "Showing ${filtered.size} / ${loadedApps.size} $filterName package(s)"
        val textPrimary = Color.parseColor(if (isDark) "#F2F2F5" else "#0F172A")
        val textMuted = Color.parseColor(if (isDark) "#8A8A98" else "#475569")

        filtered.take(120).forEach { app ->
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                val sel = selectedBatchPackages.contains(app.packageName)
                background = makeRoundedBg(if (isDark) "#16161D" else "#F1F5F9", if (sel) "#00E5FF" else if (isDark) "#23232E" else "#CBD5E1", 12f)
            }
            val header = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val cb = CheckBox(activity).apply {
                isChecked = selectedBatchPackages.contains(app.packageName)
                isEnabled = !app.isProtected
                minWidth = dp(48)
                minHeight = dp(48)
                setOnCheckedChangeListener { _, checked ->
                    if (checked) selectedBatchPackages.add(app.packageName) else selectedBatchPackages.remove(app.packageName)
                    renderAppsList()
                }
            }
            header.addView(cb)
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
            val sizeTag = if (app.estimatedSizeKb > 0L) " · ${app.estimatedSizeKb / 1024L}MB" else ""
            nameBox.addView(TextView(activity).apply {
                text = "${app.packageName}$sizeTag"
                setTextColor(textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.MONOSPACE
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.MIDDLE
            })
            header.addView(nameBox)
            if (app.sensitivePermCount > 0) {
                header.addView(TextView(activity).apply {
                    text = "${app.sensitivePermCount} Priv"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                    setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                    setTextColor(Color.parseColor("#F59E0B"))
                    background = makeRoundedBg(if (isDark) "#231B12" else "#FEF3C7", "#F59E0B", 99f)
                    setPadding(dp(7), dp(3), dp(7), dp(3))
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(4) }
                })
            }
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
            val btnExportApk = makeAppActionButton("APK", enabled = true, danger = false) {
                extractInstalledAppApks(app.packageName, app.label, "1")
            }
            btns1.addView(btnFreeze, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) })
            btns1.addView(btnStop, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) })
            btns1.addView(btnPerms, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) })
            btns1.addView(btnExportApk, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f))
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
        val engine = transportClient ?: return
        if (!engine.isConnected()) {
            Toast.makeText(activity, "UID 2000 engine stopped", Toast.LENGTH_SHORT).show()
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
        val engine = transportClient ?: return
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
                                            val pmFailed = r.stdout.contains("Failure [") || r.stderr.contains("Failure [")
                                            if (r.exitCode == 0 && !pmFailed) {
                                                val past = if (granted) "revoked" else "granted"
                                                Toast.makeText(activity, "$shortName $past", Toast.LENGTH_SHORT).show()
                                                dialog.dismiss()
                                                showPermissionsAndAppOpsDialog(app)
                                            } else {
                                                val msg = r.stderr.ifBlank { r.stdout }.take(80)
                                                Toast.makeText(activity, "Failed: $msg", Toast.LENGTH_SHORT).show()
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
            if (inRuntime && line.startsWith("User ") && line.endsWith(":") && !line.startsWith("User 0:")) {
                inRuntime = false
                continue
            }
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
            val line = rawLine.trim().removePrefix("Uid mode:").trim()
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
        val engine = transportClient ?: run {
            finishAdbInstall(false, "UID 2000 transport unavailable.")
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
        engine: DaemonTransportClient,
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
        engine: DaemonTransportClient,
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
                runCatching { transportClient?.executeShellV2("pm install-abandon $adbSid", timeoutMs = 8_000L) }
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

    private fun refreshRecentShellChips() {
        val row = recentShellRow ?: return
        val scroll = recentShellScroll ?: return
        row.removeAllViews()
        if (recentShellCommands.isEmpty()) {
            scroll.visibility = View.GONE
            return
        }
        scroll.visibility = View.VISIBLE
        recentShellCommands.forEach { cmd ->
            val label = if (cmd.length > 26) "${cmd.take(25)}…" else cmd
            val chip = Button(activity).apply {
                isAllCaps = false
                text = label
                minWidth = 0
                minHeight = dp(48)
                setPadding(dp(10), 0, dp(10), 0)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(FerriteThemeTokens.ACCENT_CYAN)
                background = makeRoundedBg("#111625", "#26324A", 10f)
                setOnClickListener {
                    etShellCommand.setText(cmd)
                    etShellCommand.setSelection(cmd.length)
                }
            }
            row.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(6)
            })
        }
    }

    // ---- Dual-Mode Shell (UID 2000 or Sandbox sh fallback) ----

    private fun runShellCommand(rawCommand: String, skipDangerCheck: Boolean = false) {
        if (AppLockManager.isDuressSessionActive()) return
        val command = rawCommand.trim()
        if (command.isEmpty()) {
            Toast.makeText(activity, "Enter a command first", Toast.LENGTH_SHORT).show()
            return
        }
        if (!skipDangerCheck && isDangerousShellCommand(command)) {
            showConfirmDialog(
                title = "Confirm Destructive Command",
                message = "The command '${command.take(120)}' modifies system state, clears app data, or deletes files. Proceed?",
                confirmLabel = "Execute Anyway",
                danger = true
            ) {
                runShellCommand(command, skipDangerCheck = true)
            }
            return
        }
        if (!isShellRunning.compareAndSet(false, true)) {
            Toast.makeText(activity, "A command is already running — tap Stop first", Toast.LENGTH_SHORT).show()
            return
        }
        val updatedHistory = ReadinessDiagnostics.pushShellHistory(recentShellCommands, command)
        recentShellCommands.clear()
        recentShellCommands.addAll(updatedHistory)
        refreshRecentShellChips()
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
                val engine = transportClient
                if (engine == null || !engine.isConnected()) {
                    launchError = "UID 2000 transport disconnected."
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
            shellRawOutputFull = finalOutput
            lastShellStatusText = meta

            mainHandler.post {
                if (isDetached.get()) return@post
                tvShellMeta.text = meta
                renderFilteredShellOutput()
                updateShellActionStates()
                applyTheme(isDark)
                scrollShellOutput.post { scrollShellOutput.fullScroll(View.FOCUS_DOWN) }
            }
        }
    }

    private fun renderFilteredShellOutput() {
        val raw = shellRawOutputFull.ifBlank { lastShellOutputText }
        if (raw.isBlank()) {
            tvShellOutput.text = "Output appears here."
            return
        }
        val query = shellSearchQuery.lowercase(Locale.ROOT)
        val lvl = shellLevelFilter
        if (query.isEmpty() && lvl == "ALL") {
            tvShellOutput.text = raw
            return
        }
        val lines = raw.lineSequence().filter { line ->
            val qMatch = query.isEmpty() || line.lowercase(Locale.ROOT).contains(query)
            val lvlMatch = when (lvl) {
                "ALL" -> true
                "E" -> line.contains(" E/") || line.contains(" E ") || line.contains("error", ignoreCase = true)
                "W" -> line.contains(" W/") || line.contains(" W ") || line.contains("warn", ignoreCase = true)
                "I" -> line.contains(" I/") || line.contains(" I ")
                "D" -> line.contains(" D/") || line.contains(" D ")
                "V" -> line.contains(" V/") || line.contains(" V ")
                else -> true
            }
            qMatch && lvlMatch
        }.toList()
        tvShellOutput.text = if (lines.isEmpty()) "(No matching lines)" else lines.joinToString("\n")
    }

    private fun saveShellLogToFiles() {
        val raw = tvShellOutput.text?.toString().orEmpty()
        if (raw.isBlank() || raw == "Output appears here.") {
            FerriteBannerHost.show(activity, "Nothing to save yet", tone = FerriteBannerHost.Tone.WARNING, isDark = isDark)
            return
        }
        ioExecutor.execute {
            val savedPath = runCatching {
                val dir = File(activity.filesDir, "zarchive_workspace").apply { mkdirs() }
                val out = File(dir, "adb_shell_log_${System.currentTimeMillis()}.txt")
                out.writeText(raw)
                out.name
            }.getOrNull()
            mainHandler.post {
                if (isDetached.get()) return@post
                if (savedPath != null) {
                    FerriteBannerHost.show(activity, "Saved $savedPath to ZArchiver workspace", tone = FerriteBannerHost.Tone.SUCCESS, isDark = isDark)
                } else {
                    FerriteBannerHost.show(activity, "Failed to save shell log", tone = FerriteBannerHost.Tone.ERROR, isDark = isDark)
                }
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
        shellRawOutputFull = ""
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
        private const val SEC_SHELL = 0
        private const val SEC_APPS = 1
        private const val SEC_TWEAKS = 2
        private const val SEC_BROKER = 3
        private const val SEC_CONNECTION = 4

        private const val MODE_APPS = SEC_APPS
        private const val MODE_INSTALLER = SEC_APPS
        private const val MODE_SHELL = SEC_SHELL
        private const val MODE_TWEAKS = SEC_TWEAKS
        private const val MODE_BROKER = SEC_BROKER

        private const val PREF_SEC_SHELL_OPEN = "adb_sec_shell_open"
        private const val PREF_SEC_APPS_OPEN = "adb_sec_apps_open"
        private const val PREF_SEC_TWEAKS_OPEN = "adb_sec_tweaks_open"
        private const val PREF_SEC_BROKER_OPEN = "adb_sec_broker_open"
        private const val PREF_SEC_CONNECTION_OPEN = "adb_sec_conn_open"

        private const val FILTER_USER = 0
        private const val FILTER_SYSTEM = 1
        private const val FILTER_FROZEN = 2
        private const val FILTER_LARGE_CACHE = 3
        private const val FILTER_RECENT = 4
        private const val PREF_CUSTOM_SHELL_SNIPPETS = "v72_adb_custom_snippets_json"

        fun isDangerousShellCommand(rawCommand: String): Boolean {
            val lower = rawCommand.trim().lowercase(Locale.ROOT)
            if (lower.isEmpty()) return false
            val tokens = listOf("pm uninstall", "pm clear", "settings put", "rm ", "rm -", "wipe", "format", "dd ", "reboot")
            return tokens.any { lower.contains(it) }
        }

        private const val IO_BUFFER_BYTES = 64 * 1024
        private const val MAX_INSPECT_ENTRIES = 512
        private const val MAX_STAGED_SPLIT_BYTES = 1024L * 1024L * 1024L
        internal const val MAX_SHELL_OUTPUT_BYTES = 256 * 1024
        private const val SHELL_TIMEOUT_MS = 20_000L
        private const val DPI_REVERT_SECONDS = 10
        const val MIN_DPI = 120
        const val MAX_DPI = 960
        val ANIMATION_SCALE_ALLOWLIST: Set<String> = setOf("0", "0.5", "1")

        private const val TONE_MUTED = 0
        private const val TONE_INFO = 1
        private const val TONE_OK = 2
        private const val TONE_ERROR = 3

        private val PERM_NAME_REGEX = Regex("^[a-zA-Z0-9._]+$")
        private val OP_NAME_REGEX = Regex("^[A-Z0-9_]+$")
        private val PHYSICAL_DENSITY_REGEX = Regex("Physical density:\\s*(\\d+)", RegexOption.IGNORE_CASE)
        private val OVERRIDE_DENSITY_REGEX = Regex("Override density:\\s*(\\d+)", RegexOption.IGNORE_CASE)

        data class WmDensityInfo(
            val physicalDensity: Int?,
            val overrideDensity: Int?
        )

        fun isAllowedAnimationScale(scale: String?): Boolean =
            scale != null && scale in ANIMATION_SCALE_ALLOWLIST

        fun buildAnimationScaleCommands(scale: String): List<String>? {
            if (!isAllowedAnimationScale(scale)) return null
            return listOf(
                "settings put global window_animation_scale $scale",
                "settings put global transition_animation_scale $scale",
                "settings put global animator_duration_scale $scale"
            )
        }

        fun buildPhantomProcessCommands(disableKiller: Boolean): List<String> = if (disableKiller) {
            listOf(
                "device_config set_sync_disabled_for_tests persistent",
                "device_config put activity_manager max_phantom_processes 2147483647",
                "settings put global settings_enable_monitor_phantom_procs false"
            )
        } else {
            listOf(
                "device_config set_sync_disabled_for_tests none",
                "device_config delete activity_manager max_phantom_processes",
                "settings delete global settings_enable_monitor_phantom_procs"
            )
        }

        fun clampDpi(raw: Int): Int = raw.coerceIn(MIN_DPI, MAX_DPI)

        fun parseWmDensityOutput(output: String): WmDensityInfo? {
            if (output.isBlank()) return null
            val physical = PHYSICAL_DENSITY_REGEX.find(output)?.groupValues?.getOrNull(1)?.toIntOrNull()
            val override = OVERRIDE_DENSITY_REGEX.find(output)?.groupValues?.getOrNull(1)?.toIntOrNull()
            return if (physical == null && override == null) null else WmDensityInfo(physical, override)
        }

        fun buildDpiRevertCommand(priorOverrideDpi: Int?): String =
            if (priorOverrideDpi != null) "wm density ${clampDpi(priorOverrideDpi)}" else "wm density reset"

        /**
         * Parses multi-line "pm path <pkg>" output and strictly accepts only validated
         * absolute "package:/path/to/app.apk" paths with no traversal or NUL bytes.
         */
        fun parsePmPathOutput(output: String): List<String> {
            if (output.isBlank()) return emptyList()
            val results = LinkedHashSet<String>()
            for (line in output.lineSequence()) {
                val trimmed = line.trim()
                if (!trimmed.startsWith("package:")) continue
                val path = trimmed.removePrefix("package:").trim()
                if (!path.startsWith("/") || !path.lowercase(Locale.ROOT).endsWith(".apk")) continue
                if (path.contains("..") || path.contains('\u0000') || path.contains('\n') || path.contains('\r')) continue
                results.add(path)
            }
            return results.toList()
        }
    }
}
