package com.example.floatingvolume

import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONArray
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Dedicated controller for Ferrite v6.0.1 More tab:
 * - Explicit searchable registry filter (NEVER touches hidden sheetContent* hosts — Guard #7)
 * - Honest 6/6 auto-collapsing Permissions & OEM Health card (Guard #6)
 * - Power Tools card + Unified RAG Memory Manager bottom sheet (Guard #8)
 * - 1-Tap Copy Diagnostics (off-main RAG count with lifecycle guard — Guard #5)
 */
class MoreTabController(
    private val activity: Activity,
    private val prefs: SharedPreferences,
    private val isAccessibilityEnabled: () -> Boolean,
    private val onFixOverlay: () -> Unit,
    private val onFixAccessibility: () -> Unit,
    private val onFixWriteSettings: () -> Unit,
    private val onFixNotifications: () -> Unit,
    private val onFixBatteryOpt: () -> Unit,
    private val onFixOemAutostart: () -> Unit,
    private val onOpenClipboardSheet: () -> Unit,
    private val onOpenAssistiveSheet: () -> Unit,
    private val onOpenSmartShotTab: () -> Unit,
    private val onRagChanged: () -> Unit,
    private val onReloadSavedSettings: () -> Unit = {},
    private val onOpenGuidedSetup: () -> Unit = {},
    private val onRestartFloatingService: () -> Unit = {},
    private val onOpenExportHub: () -> Unit = {}
) {

    private data class SearchableRow(
        val rowView: View,
        val keywords: String
    )

    private data class SearchEntry(
        val cardView: View,
        val keywords: String,
        val isPermissionsCard: Boolean = false,
        val rows: List<SearchableRow> = emptyList()
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val bgExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "MoreTabIo").apply { isDaemon = true }
    }

    @Volatile
    private var isDetached = false
    private var isDarkTheme = true
    private var userExpandedPermissions = false
    private var activeQuery = ""

    // Guard #8: track RAG bottom sheet & all AlertDialogs and dismiss cleanly in detach()
    private var ragManagerDialog: Dialog? = null
    private val activeDialogs = java.util.concurrent.CopyOnWriteArrayList<Dialog>()

    fun showTrackedDialog(dialog: Dialog) {
        if (isDetached || activity.isFinishing || activity.isDestroyed) return
        activeDialogs.add(dialog)
        dialog.setOnDismissListener { activeDialogs.remove(dialog) }
        runCatching { dialog.show() }.onFailure { activeDialogs.remove(dialog) }
    }

    private fun trackExternalDialog(dialog: Dialog) {
        if (isDetached || activity.isFinishing || activity.isDestroyed) {
            runCatching { dialog.dismiss() }
            return
        }
        activeDialogs.add(dialog)
        dialog.setOnDismissListener { activeDialogs.remove(dialog) }
    }

    // Guard #1: strong field reference so Android's WeakHashMap cannot GC listener
    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        if (!isDetached) {
            mainHandler.post {
                if (!isDetached && !activity.isFinishing && !activity.isDestroyed) {
                    refresh()
                }
            }
        }
    }

    // Search views
    private var etMoreSearch: EditText? = null
    private var btnMoreSearchClear: TextView? = null
    private var tvMoreSearchEmpty: TextView? = null
    private val searchableCards = mutableListOf<SearchEntry>()

    // Permissions health card views
    private var cardMorePermissionsHealth: View? = null
    private var rowMorePermHealthHeader: View? = null
    private var tvMorePermHealthTitle: TextView? = null
    private var tvMorePermHealthBadge: TextView? = null
    private var tvMorePermHealthChevron: TextView? = null
    private var layoutMorePermHealthBody: View? = null

    private var rowPermOverlay: View? = null
    private var tvPermOverlayBadge: TextView? = null
    private var rowPermA11y: View? = null
    private var tvPermA11yBadge: TextView? = null
    private var rowPermWrite: View? = null
    private var tvPermWriteBadge: TextView? = null
    private var rowPermNotif: View? = null
    private var tvPermNotifBadge: TextView? = null
    private var rowPermBattery: View? = null
    private var tvPermBatteryBadge: TextView? = null
    private var rowPermAutostart: View? = null
    private var tvPermAutostartBadge: TextView? = null
    private var btnMoreGuidedSetup: TextView? = null
    private var btnMoreRestartService: TextView? = null

    // Android Toolbox card views
    private var cardMoreAndroidToolbox: View? = null
    private var rowMoreToolboxLauncher: View? = null
    private var rowMoreToolboxFavorites: View? = null
    private var rowMoreToolboxShortcuts: View? = null

    // Power Tools card views
    private var cardMorePowerTools: View? = null
    private var rowMorePowerClipboard: View? = null
    private var tvMorePowerClipboardCount: TextView? = null
    private var rowMorePowerRag: View? = null
    private var tvMorePowerRagCount: TextView? = null
    private var rowMorePowerAssistive: View? = null
    private var tvMorePowerAssistiveStatus: TextView? = null
    private var rowMorePowerSmartShot: View? = null
    private var tvMorePowerSmartShotStatus: TextView? = null

    // Audio & Behavior + Data & Diagnostics + Maintenance cards
    private var cardMoreAudioBehavior: View? = null
    private var cardMoreGesturesQuiet: View? = null
    private var cardMoreDataSafety: View? = null
    private var rowSheetPerAppRules: View? = null
    private var rowSheetBackupRestore: View? = null
    private var rowMoreExportDataHub: View? = null
    private var rowMoreHeadphoneGuard: View? = null
    private var tvMoreScentHeadphoneGuard: TextView? = null
    private var rowMoreVolumeHistory: View? = null
    private var tvMoreScentVolumeHistory: TextView? = null
    private var rowMoreTaskerIntents: View? = null
    private var rowMoreOpenSourceLicenses: View? = null
    private var rowMoreCrashLogs: View? = null
    private var tvMoreCrashLogsBadge: TextView? = null
    private var rowMoreSecretAuditLog: View? = null
    private var switchMoreDiscreetAlias: Switch? = null
    private var tvMoreDiscreetWarning: TextView? = null
    private var btnMoreCopyDiagnostics: TextView? = null
    private var cardMoreMaintenance: View? = null

    fun attach() {
        isDetached = false
        isDarkTheme = prefs.getBoolean(FloatingVolumeService.KEY_DARK_THEME, true)

        etMoreSearch = activity.findViewById(R.id.etMoreSearch)
        btnMoreSearchClear = activity.findViewById(R.id.btnMoreSearchClear)
        tvMoreSearchEmpty = activity.findViewById(R.id.tvMoreSearchEmpty)

        cardMorePermissionsHealth = activity.findViewById(R.id.cardMorePermissionsHealth)
        rowMorePermHealthHeader = activity.findViewById(R.id.rowMorePermHealthHeader)
        tvMorePermHealthTitle = activity.findViewById(R.id.tvMorePermHealthTitle)
        tvMorePermHealthBadge = activity.findViewById(R.id.tvMorePermHealthBadge)
        tvMorePermHealthChevron = activity.findViewById(R.id.tvMorePermHealthChevron)
        layoutMorePermHealthBody = activity.findViewById(R.id.layoutMorePermHealthBody)

        rowPermOverlay = activity.findViewById(R.id.rowMorePermOverlay)
        tvPermOverlayBadge = activity.findViewById(R.id.tvMorePermOverlayBadge)
        rowPermA11y = activity.findViewById(R.id.rowMorePermA11y)
        tvPermA11yBadge = activity.findViewById(R.id.tvMorePermA11yBadge)
        rowPermWrite = activity.findViewById(R.id.rowMorePermWrite)
        tvPermWriteBadge = activity.findViewById(R.id.tvMorePermWriteBadge)
        rowPermNotif = activity.findViewById(R.id.rowMorePermNotif)
        tvPermNotifBadge = activity.findViewById(R.id.tvMorePermNotifBadge)
        rowPermBattery = activity.findViewById(R.id.rowMorePermBattery)
        tvPermBatteryBadge = activity.findViewById(R.id.tvMorePermBatteryBadge)
        rowPermAutostart = activity.findViewById(R.id.rowMorePermAutostart)
        tvPermAutostartBadge = activity.findViewById(R.id.tvMorePermAutostartBadge)
        btnMoreGuidedSetup = activity.findViewById(R.id.btnMoreGuidedSetup)
        btnMoreRestartService = activity.findViewById(R.id.btnMoreRestartService)

        cardMoreAndroidToolbox = activity.findViewById(R.id.cardMoreAndroidToolbox)
        rowMoreToolboxLauncher = activity.findViewById(R.id.rowMoreToolboxLauncher)
        rowMoreToolboxFavorites = activity.findViewById(R.id.rowMoreToolboxFavorites)
        rowMoreToolboxShortcuts = activity.findViewById(R.id.rowMoreToolboxShortcuts)

        cardMorePowerTools = activity.findViewById(R.id.cardMorePowerTools)
        rowMorePowerClipboard = activity.findViewById(R.id.rowMorePowerClipboard)
        tvMorePowerClipboardCount = activity.findViewById(R.id.tvMorePowerClipboardCount)
        rowMorePowerRag = activity.findViewById(R.id.rowMorePowerRag)
        tvMorePowerRagCount = activity.findViewById(R.id.tvMorePowerRagCount)
        rowMorePowerAssistive = activity.findViewById(R.id.rowMorePowerAssistive)
        tvMorePowerAssistiveStatus = activity.findViewById(R.id.tvMorePowerAssistiveStatus)
        rowMorePowerSmartShot = activity.findViewById(R.id.rowMorePowerSmartShot)
        tvMorePowerSmartShotStatus = activity.findViewById(R.id.tvMorePowerSmartShotStatus)

        cardMoreAudioBehavior = activity.findViewById(R.id.cardMoreAudioBehavior)
        cardMoreGesturesQuiet = activity.findViewById(R.id.cardMoreGesturesQuiet)
        cardMoreDataSafety = activity.findViewById(R.id.cardMoreDataSafety)
        rowSheetPerAppRules = activity.findViewById(R.id.rowSheetPerAppRules)
        rowSheetBackupRestore = activity.findViewById(R.id.rowSheetBackupRestore)
        rowMoreExportDataHub = activity.findViewById(R.id.rowMoreExportDataHub)
        rowMoreHeadphoneGuard = activity.findViewById(R.id.rowMoreHeadphoneGuard)
        tvMoreScentHeadphoneGuard = activity.findViewById(R.id.tvMoreScentHeadphoneGuard)
        rowMoreVolumeHistory = activity.findViewById(R.id.rowMoreVolumeHistory)
        tvMoreScentVolumeHistory = activity.findViewById(R.id.tvMoreScentVolumeHistory)
        rowMoreTaskerIntents = activity.findViewById(R.id.rowMoreTaskerIntents)
        rowMoreOpenSourceLicenses = activity.findViewById(R.id.rowMoreOpenSourceLicenses)
        rowMoreCrashLogs = activity.findViewById(R.id.rowMoreCrashLogs)
        tvMoreCrashLogsBadge = activity.findViewById(R.id.tvMoreCrashLogsBadge)
        rowMoreSecretAuditLog = activity.findViewById(R.id.rowMoreSecretAuditLog)
        switchMoreDiscreetAlias = activity.findViewById(R.id.switchMoreDiscreetAlias)
        tvMoreDiscreetWarning = activity.findViewById(R.id.tvMoreDiscreetWarning)
        btnMoreCopyDiagnostics = activity.findViewById(R.id.btnMoreCopyDiagnostics)
        cardMoreMaintenance = activity.findViewById(R.id.cardMoreMaintenance)

        // Guard #7: Register ONLY explicit visible cards and visible rows (NEVER traverse hidden sheetContent* hosts)
        searchableCards.clear()
        cardMorePermissionsHealth?.let {
            val permRows = listOfNotNull(
                rowPermOverlay?.let { r -> SearchableRow(r, "overlay draw display over apps floating") },
                rowPermA11y?.let { r -> SearchableRow(r, "accessibility a11y capture instant screenshot circle") },
                rowPermWrite?.let { r -> SearchableRow(r, "write settings brightness system modify") },
                rowPermNotif?.let { r -> SearchableRow(r, "notifications post foreground alert") },
                rowPermBattery?.let { r -> SearchableRow(r, "battery optimization unrestricted doze background") },
                rowPermAutostart?.let { r -> SearchableRow(r, "oem autostart hyperos miui xiaomi samsung oppo vivo background") }
            )
            searchableCards.add(
                SearchEntry(
                    it,
                    "permissions health status system oem setup guide restart recovery troubleshoot stopped",
                    isPermissionsCard = true,
                    rows = permRows
                )
            )
        }
        cardMoreAndroidToolbox?.let {
            val toolboxRows = listOfNotNull(
                rowMoreToolboxLauncher?.let { r -> SearchableRow(r, "launcher apps app info search open") },
                rowMoreToolboxFavorites?.let { r -> SearchableRow(r, "favorites pinned quick launch apps star") },
                rowMoreToolboxShortcuts?.let { r -> SearchableRow(r, "storage all apps sound display battery accessibility developer settings shortcuts") }
            )
            searchableCards.add(
                SearchEntry(
                    it,
                    "android toolbox launcher apps favorites storage all apps sound display battery accessibility developer",
                    rows = toolboxRows
                )
            )
        }
        cardMorePowerTools?.let {
            val powerRows = listOfNotNull(
                rowMorePowerClipboard?.let { r -> SearchableRow(r, "clipboard vault history copy paste clips") },
                rowMorePowerRag?.let { r -> SearchableRow(r, "rag memory manager documents ai knowledge embeddings") },
                rowMorePowerAssistive?.let { r -> SearchableRow(r, "assistive menu tiles quick actions dock") },
                rowMorePowerSmartShot?.let { r -> SearchableRow(r, "smart screenshot cutout lasso oval rect ocr") }
            )
            searchableCards.add(
                SearchEntry(
                    it,
                    "power tools utilities",
                    rows = powerRows
                )
            )
        }
        cardMoreAudioBehavior?.let {
            searchableCards.add(
                SearchEntry(
                    it,
                    "audio behavior theme dark light stream media ring alarm volume step cap haptic vibration hold repeat boot rotate toast"
                )
            )
        }
        cardMoreGesturesQuiet?.let {
            searchableCards.add(
                SearchEntry(
                    it,
                    "gestures double tap triple tap flick swipe diagonal long press quiet hours schedule bedtime preset dnd do not disturb"
                )
            )
        }
        cardMoreDataSafety?.let {
            val dataRows = listOfNotNull(
                rowSheetPerAppRules?.let { r -> SearchableRow(r, "per app rules exclusions hide foreground") },
                rowSheetBackupRestore?.let { r -> SearchableRow(r, "backup restore json export import config undo rollback") },
                rowMoreExportDataHub?.let { r -> SearchableRow(r, "export data hub chats zip archive reports markdown memory models bundle") },
                rowMoreHeadphoneGuard?.let { r -> SearchableRow(r, "headphone safety guard ceiling limit volume listening reminder break") },
                rowMoreVolumeHistory?.let { r -> SearchableRow(r, "volume history timeline privacy clear log audit changes triggers") },
                rowMoreTaskerIntents?.let { r -> SearchableRow(r, "tasker macrodroid automate intent broadcast automation preset sleep timer") },
                rowMoreOpenSourceLicenses?.let { r -> SearchableRow(r, "open source licenses attribution apache 2.0 mit aosp boringssl mincrypt spake25519 gogibeta cache cleaner credits") },
                rowMoreCrashLogs?.let { r -> SearchableRow(r, "crash log stacktrace ring buffer uncaught error debug") },
                rowMoreSecretAuditLog?.let { r -> SearchableRow(r, "app lock attempt audit log security failed pin unlock history") },
                switchMoreDiscreetAlias?.let { r -> SearchableRow(r, "discreet launcher alias disguise system tuner icon stealth") },
                btnMoreCopyDiagnostics?.let { r -> SearchableRow(r, "copy diagnostics debug report ram thermal log") }
            )
            searchableCards.add(
                SearchEntry(
                    it,
                    "data diagnostics safety crash audit discreet alias",
                    rows = dataRows
                )
            )
        }
        cardMoreMaintenance?.let {
            searchableCards.add(
                SearchEntry(
                    it,
                    "maintenance reset factory defaults restore wipe"
                )
            )
        }

        wireSearch()
        wirePermissionsCard()
        wirePowerToolsAndDiagnostics()

        prefs.registerOnSharedPreferenceChangeListener(prefListener)
        refresh()
    }

    private fun wireSearch() {
        etMoreSearch?.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                activeQuery = s?.toString()?.trim()?.lowercase(Locale.US).orEmpty()
                btnMoreSearchClear?.visibility = if (activeQuery.isNotEmpty()) View.VISIBLE else View.GONE
                applySearchFilter()
            }
        })
        btnMoreSearchClear?.setOnClickListener {
            etMoreSearch?.setText("")
        }
    }

    private fun applySearchFilter() {
        var visibleCount = 0
        for (entry in searchableCards) {
            if (activeQuery.isEmpty()) {
                entry.cardView.visibility = View.VISIBLE
                entry.rows.forEach { it.rowView.visibility = View.VISIBLE }
                visibleCount++
                if (entry.isPermissionsCard) {
                    updatePermissionsCollapseState()
                }
                continue
            }

            if (entry.rows.isNotEmpty()) {
                val cardLevelMatch = MoreTabSearchController.matchesQuery(entry.keywords, activeQuery)
                var anyRowMatch = false
                for (row in entry.rows) {
                    if (MoreTabSearchController.matchesQuery(row.keywords, activeQuery)) {
                        anyRowMatch = true
                        break
                    }
                }
                val showCard = anyRowMatch || cardLevelMatch
                entry.cardView.visibility = if (showCard) View.VISIBLE else View.GONE
                if (showCard) {
                    visibleCount++
                    MoreTabSearchController.pulseHighlightView(entry.cardView)
                    for (row in entry.rows) {
                        row.rowView.visibility = if (!anyRowMatch || MoreTabSearchController.matchesQuery(row.keywords, activeQuery)) {
                            View.VISIBLE
                        } else {
                            View.GONE
                        }
                    }
                }
                if (entry.isPermissionsCard) {
                    if (showCard) {
                        layoutMorePermHealthBody?.visibility = View.VISIBLE
                    } else {
                        updatePermissionsCollapseState()
                    }
                }
            } else {
                val matches = MoreTabSearchController.matchesQuery(entry.keywords, activeQuery)
                entry.cardView.visibility = if (matches) View.VISIBLE else View.GONE
                if (matches) {
                    visibleCount++
                    MoreTabSearchController.pulseHighlightView(entry.cardView)
                }
            }
        }
        tvMoreSearchEmpty?.visibility = if (activeQuery.isNotEmpty() && visibleCount == 0) View.VISIBLE else View.GONE
    }

    private fun wirePermissionsCard() {
        rowMorePermHealthHeader?.setOnClickListener {
            userExpandedPermissions = !userExpandedPermissions
            updatePermissionsCollapseState()
        }
        rowPermOverlay?.setOnClickListener { onFixOverlay() }
        rowPermA11y?.setOnClickListener { onFixAccessibility() }
        rowPermWrite?.setOnClickListener { onFixWriteSettings() }
        rowPermNotif?.setOnClickListener { onFixNotifications() }
        rowPermBattery?.setOnClickListener { onFixBatteryOpt() }
        rowPermAutostart?.setOnClickListener {
            // Guard #6: persist oem_autostart_confirmed when user opens/confirms OEM autostart
            prefs.edit().putBoolean(FloatingVolumeService.KEY_OEM_AUTOSTART_CONFIRMED, true).apply()
            onFixOemAutostart()
            refresh()
        }
        btnMoreGuidedSetup?.setOnClickListener { onOpenGuidedSetup() }
        btnMoreRestartService?.setOnClickListener {
            onRestartFloatingService()
            refresh()
        }
    }

    private fun wirePowerToolsAndDiagnostics() {
        rowMorePowerClipboard?.setOnClickListener { onOpenClipboardSheet() }
        rowMorePowerRag?.setOnClickListener { showRagMemoryManagerSheet() }
        rowMorePowerAssistive?.setOnClickListener { onOpenAssistiveSheet() }
        rowMorePowerSmartShot?.setOnClickListener { onOpenSmartShotTab() }
        rowMoreExportDataHub?.setOnClickListener { onOpenExportHub() }
        rowMoreHeadphoneGuard?.setOnClickListener {
            HeadphoneSafetyGuard.showSafetySheet(activity, prefs, isDarkTheme) {
                FloatingVolumeWidgetProvider.requestRefresh(activity)
                FloatingSleepTimerWidgetProvider.requestRefresh(activity)
                if (FloatingVolumeService.isInstanceRunning) {
                    runCatching {
                        activity.startService(
                            Intent(activity, FloatingVolumeService::class.java).apply {
                                action = FloatingVolumeService.ACTION_REFRESH_APPEARANCE
                            }
                        )
                    }
                }
                refresh()
            }?.let { trackExternalDialog(it) }
        }
        rowMoreVolumeHistory?.setOnClickListener {
            val undoTs = prefs.getLong(FloatingVolumeService.KEY_LAST_UNDO_TS_MS, 0L)
            val undoVol = prefs.getInt(FloatingVolumeService.KEY_LAST_UNDO_VOL, -1)
            val canUndo = FloatingVolumeService.isInstanceRunning && undoVol >= 0 && (System.currentTimeMillis() - undoTs) <= 5 * 60_000L
            VolumeHistoryStore.showHistorySheet(
                activity = activity,
                prefs = prefs,
                isDark = isDarkTheme,
                canUndoLatest = canUndo,
                onUndoLatest = {
                    if (FloatingVolumeService.isInstanceRunning) {
                        runCatching {
                            activity.startService(
                                Intent(activity, FloatingVolumeService::class.java).apply {
                                    action = FloatingVolumeService.ACTION_UNDO_VOLUME
                                }
                            )
                        }
                    }
                    refresh()
                },
                onChanged = { refresh() }
            )?.let { trackExternalDialog(it) }
        }
        rowMoreTaskerIntents?.setOnClickListener {
            trackExternalDialog(AutomationActionReceiver.showTaskerReferenceDialog(activity, isDarkTheme))
        }
        rowMoreOpenSourceLicenses?.setOnClickListener {
            showOpenSourceLicensesDialog()
        }
        rowMoreCrashLogs?.setOnClickListener {
            showCrashLogViewerDialog()
        }
        rowMoreSecretAuditLog?.setOnClickListener {
            showSecretAuditLogDialog()
        }
        switchMoreDiscreetAlias?.let { sw ->
            val currentDiscreet = isDiscreetAliasEnabled()
            sw.isChecked = currentDiscreet
            tvMoreDiscreetWarning?.visibility = View.VISIBLE
            sw.setOnCheckedChangeListener { _, checked ->
                if (checked == isDiscreetAliasEnabled()) return@setOnCheckedChangeListener
                if (checked) {
                    FerriteDialogCompat.showDialog(
                        context = activity,
                        title = "Enable Discreet System Tuner Icon?",
                        message = "Switches the launcher icon to 'System Tuner'. OEM launchers may remove or reset pinned home-screen shortcuts when changing app aliases.",
                        positiveText = "Switch Icon",
                        onPositive = {
                            applyDiscreetLauncherAlias(true)
                            tvMoreDiscreetWarning?.text = "Active: Discreet 'System Tuner' icon enabled. Pinned launcher shortcuts may need re-pinning."
                        },
                        negativeText = "Cancel",
                        isDark = isDarkTheme,
                        onNegative = {
                            sw.isChecked = false
                        }
                    )?.let { trackExternalDialog(it) }
                } else {
                    applyDiscreetLauncherAlias(false)
                    tvMoreDiscreetWarning?.text = "Default Ferrite launcher icon active. Note: toggling aliases causes OEM launchers to clear pinned shortcuts."
                }
            }
        }
        btnMoreCopyDiagnostics?.setOnClickListener { copyDiagnosticsAsync() }
    }

    private fun isDiscreetAliasEnabled(): Boolean {
        val pm = activity.packageManager
        val alias = android.content.ComponentName(activity.packageName, "${activity.packageName}.MainActivityDiscreet")
        val state = runCatching { pm.getComponentEnabledSetting(alias) }.getOrDefault(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT)
        return state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
    }

    private fun applyDiscreetLauncherAlias(enableDiscreet: Boolean) {
        val pm = activity.packageManager
        val mainComp = android.content.ComponentName(activity.packageName, "${activity.packageName}.MainActivity")
        val discreetComp = android.content.ComponentName(activity.packageName, "${activity.packageName}.MainActivityDiscreet")
        val flags = PackageManager.DONT_KILL_APP
        runCatching {
            if (enableDiscreet) {
                pm.setComponentEnabledSetting(discreetComp, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, flags)
                pm.setComponentEnabledSetting(mainComp, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, flags)
            } else {
                pm.setComponentEnabledSetting(mainComp, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, flags)
                pm.setComponentEnabledSetting(discreetComp, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, flags)
            }
            FerriteBannerHost.show(
                activity,
                if (enableDiscreet) "Launcher icon switched to System Tuner" else "Restored Ferrite launcher icon",
                tone = FerriteBannerHost.Tone.INFO,
                isDark = isDarkTheme
            )
        }.onFailure { err ->
            FerriteBannerHost.show(
                activity,
                "Could not switch launcher alias: ${err.message ?: "unsupported"}",
                tone = FerriteBannerHost.Tone.ERROR,
                isDark = isDarkTheme
            )
        }
    }

    private fun showCrashLogViewerDialog() {
        if (isDetached || activity.isFinishing || activity.isDestroyed) return
        val entries = CrashLogStore.readLogs(activity)
        val bodyText = if (entries.isEmpty()) {
            "No sanitized crash entries recorded in filesDir/crash_log.txt.\n\nAll uncaught exceptions automatically strip Bearer tokens, API keys, PINs, and user sandbox paths."
        } else {
            entries.joinToString("\n\n════════════════════\n\n")
        }
        val dialog = Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            if (AppLockManager.getInstance(activity).shouldUseFlagSecure()) {
                window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
        val bg = Color.parseColor(if (isDarkTheme) "#0E0E12" else "#FFFFFF")
        val stroke = Color.parseColor(if (isDarkTheme) "#1E1E26" else "#E2E8F0")
        val subBg = Color.parseColor(if (isDarkTheme) "#16161D" else "#F1F5F9")
        val textPrimary = Color.parseColor(if (isDarkTheme) "#F2F2F5" else "#0F172A")
        val accent = Color.parseColor(if (isDarkTheme) "#06B6D4" else "#0284C7")
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(16))
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(bg)
                setStroke(dp(1), stroke)
            }
        }
        root.addView(TextView(activity).apply {
            text = "Sanitized Crash Ring Buffer (${entries.size}/3)"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
        })
        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(300)).apply {
                topMargin = dp(10)
                bottomMargin = dp(12)
            }
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(subBg)
                setStroke(dp(1), stroke)
            }
        }
        scroll.addView(TextView(activity).apply {
            text = bodyText
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setTextIsSelectable(true)
        })
        root.addView(scroll)

        val btnRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val btnClear = TextView(activity).apply {
            text = "Clear"
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setTextColor(Color.parseColor("#EF4444"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(subBg)
                setStroke(dp(1), Color.parseColor("#EF4444"))
            }
            setOnClickListener {
                CrashLogStore.clearLogs(activity)
                refresh()
                dialog.dismiss()
                FerriteBannerHost.show(activity, "Crash log cleared", tone = FerriteBannerHost.Tone.SUCCESS, isDark = isDarkTheme)
            }
        }
        val btnCopy = TextView(activity).apply {
            text = "Copy"
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setTextColor(accent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(subBg)
                setStroke(dp(1), accent)
            }
            setOnClickListener {
                val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("Ferrite Crash Log", bodyText))
                FerriteBannerHost.show(activity, "Sanitized crash log copied", tone = FerriteBannerHost.Tone.SUCCESS, isDark = isDarkTheme)
            }
        }
        val btnClose = TextView(activity).apply {
            text = "Close"
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#2563EB"))
            }
            setOnClickListener { dialog.dismiss() }
        }
        btnRow.addView(btnClear, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        btnRow.addView(btnCopy, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        btnRow.addView(btnClose, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(btnRow)
        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout((activity.resources.displayMetrics.widthPixels * 0.92f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        trackExternalDialog(dialog)
        runCatching { dialog.show() }
    }

    private fun showSecretAuditLogDialog() {
        if (isDetached || activity.isFinishing || activity.isDestroyed) return
        val mgr = AppLockManager.getInstance(activity)
        val logs = if (mgr.duressSessionActive || mgr.isModuleLocked(AppLockManager.MOD_SETTINGS)) {
            emptyList()
        } else {
            mgr.getAttemptLog()
        }
        val fmt = java.text.SimpleDateFormat("MMM d HH:mm:ss", Locale.getDefault())
        val content = if (logs.isEmpty()) {
            "No security events recorded in this session."
        } else {
            logs.take(40).joinToString("\n") { entry ->
                "${fmt.format(java.util.Date(entry.timestampMs))} · [${entry.scopePkg}] ${entry.methodLabel} -> ${entry.outcome.name}"
            }
        }
        FerriteDialogCompat.showDialog(
            context = activity,
            title = "App Lock Attempt Audit (${logs.size})",
            message = content,
            positiveText = "Close",
            onPositive = {},
            isDark = isDarkTheme
        )?.let { trackExternalDialog(it) }
    }

    private fun showOpenSourceLicensesDialog() {
        val dialog = Dialog(activity)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        val bg = Color.parseColor(if (isDarkTheme) "#0E0E12" else "#FFFFFF")
        val stroke = Color.parseColor(if (isDarkTheme) "#1E1E26" else "#E2E8F0")
        val subBg = Color.parseColor(if (isDarkTheme) "#16161D" else "#F1F5F9")
        val textPrimary = Color.parseColor(if (isDarkTheme) "#F2F2F5" else "#0F172A")
        val textMuted = Color.parseColor(if (isDarkTheme) "#A1A1AA" else "#475569")
        val accent = Color.parseColor(if (isDarkTheme) "#00E5FF" else "#0284C7")

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(18).toFloat()
                setColor(bg)
                setStroke(dp(1), stroke)
            }
        }
        root.addView(TextView(activity).apply {
            text = "Open Source Licenses"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, dp(8))
        })

        val scroll = android.widget.ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(320))
        }
        val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

        fun addCreditBlock(name: String, license: String, detail: String) {
            val block = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(12).toFloat()
                    setColor(subBg)
                    setStroke(dp(1), stroke)
                }
            }
            block.addView(TextView(activity).apply {
                text = name
                setTextColor(textPrimary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTypeface(null, Typeface.BOLD)
            })
            block.addView(TextView(activity).apply {
                text = license
                setTextColor(accent)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.MONOSPACE
                setPadding(0, dp(2), 0, dp(4))
            })
            block.addView(TextView(activity).apply {
                text = detail
                setTextColor(textMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            })
            body.addView(block, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            })
        }

        addCreditBlock(
            name = "Android Open Source Project (AOSP)",
            license = "Apache License, Version 2.0",
            detail = "Protocol constants and wire-format specifications for the libmincrypt 524-byte RSA-2048 public key format and ADB Wireless Debugging pairing_auth framing."
        )
        addCreditBlock(
            name = "BoringSSL (spake25519)",
            license = "Apache License, Version 2.0",
            detail = "Reference protocol design, Ed25519 curve parameters, and SHA-512 transcript ordering constants used in Ferrite's pure-Kotlin SPAKE2 implementation. Zero native BoringSSL binaries are bundled."
        )
        addCreditBlock(
            name = "Cache Cleaner (gogibeta/cache-cleaner-public v1.8)",
            license = "MIT License",
            detail = "Accessibility automation workflow inspiration for safe per-app cache clearing across AOSP and OEM Settings layouts, re-implemented in pure Kotlin with a strict safety denylist."
        )
        body.addView(TextView(activity).apply {
            text = "Apache-licensed components are provided under the Apache License, Version 2.0 (http://www.apache.org/licenses/LICENSE-2.0). Cache Cleaner reference workflow is credited under the MIT License."
            setTextColor(textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(0, dp(4), 0, 0)
        })

        scroll.addView(body)
        root.addView(scroll)

        val btnClose = TextView(activity).apply {
            text = "Close"
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(null, Typeface.BOLD)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#2563EB"))
            }
            setOnClickListener { dialog.dismiss() }
        }
        root.addView(btnClose, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(12)
        })

        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            setLayout((activity.resources.displayMetrics.widthPixels * 0.92f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        trackExternalDialog(dialog)
        runCatching { dialog.show() }
    }

    fun refresh() {
        if (isDetached || activity.isFinishing || activity.isDestroyed) return
        bindPermissionsHealth()
        bindPowerTools()
        styleMoreControls()
        refreshRagCountAsync()
        applySearchFilter()
    }

    fun applyTheme(dark: Boolean) {
        isDarkTheme = dark
        if (!isDetached) refresh()
    }

    private fun styleMoreControls() {
        val primaryText = Color.parseColor(if (isDarkTheme) "#F2F2F5" else "#0F172A")
        val accentText = Color.parseColor(if (isDarkTheme) "#00E5FF" else "#0E7490")
        val hintText = Color.parseColor(if (isDarkTheme) "#8A8A98" else "#64748B")
        val subBg = Color.parseColor(if (isDarkTheme) "#16161D" else "#F1F5F9")
        val subStroke = Color.parseColor(if (isDarkTheme) "#242430" else "#CBD5E1")

        etMoreSearch?.setTextColor(primaryText)
        etMoreSearch?.setHintTextColor(hintText)
        btnMoreSearchClear?.setTextColor(hintText)
        btnMoreGuidedSetup?.apply {
            setTextColor(primaryText)
            background = GradientDrawable().apply {
                setColor(subBg)
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), subStroke)
            }
        }
        btnMoreRestartService?.apply {
            setTextColor(accentText)
            background = GradientDrawable().apply {
                setColor(subBg)
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), subStroke)
            }
        }
        btnMoreCopyDiagnostics?.apply {
            setTextColor(primaryText)
            background = GradientDrawable().apply {
                setColor(subBg)
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), subStroke)
            }
        }
    }

    // Guard #6: Honest 6/6 permissions health with API < 33 Notifications & Stock/Persisted OEM Autostart
    private fun readPermissionsState(): List<Pair<String, Boolean>> {
        val overlayOk = Settings.canDrawOverlays(activity)
        val a11yOk = isAccessibilityEnabled()
        val writeOk = Settings.System.canWrite(activity)
        val notifOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(activity, android.Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val pm = activity.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val batteryOk = pm?.isIgnoringBatteryOptimizations(activity.packageName) == true

        val mfr = Build.MANUFACTURER.lowercase(Locale.US)
        val isStockAndroid = mfr.contains("google") || mfr.contains("aosp") || mfr.contains("pixel") || mfr.contains("motorola") || mfr.contains("nothing")
        val autostartOk = isStockAndroid || prefs.getBoolean(FloatingVolumeService.KEY_OEM_AUTOSTART_CONFIRMED, false)

        return listOf(
            "Overlay" to overlayOk,
            "Accessibility" to a11yOk,
            "Write Settings" to writeOk,
            "Notifications" to notifOk,
            "Battery Opt." to batteryOk,
            "OEM Autostart" to autostartOk
        )
    }

    private fun bindPermissionsHealth() {
        val states = readPermissionsState()
        val okCount = states.count { it.second }
        val allHealthy = okCount == 6
        val stoppedUnexpectedly = FloatingVolumeService.isStoppedUnexpectedly(activity, prefs)

        tvMorePermHealthTitle?.text = when {
            stoppedUnexpectedly -> "⚠ Service Stopped · Recovery"
            allHealthy -> "✓ Permissions Healthy"
            else -> "Permissions & OEM Health"
        }
        styleStatusChip(
            tvMorePermHealthBadge,
            if (stoppedUnexpectedly) "Stopped" else "$okCount / 6",
            allHealthy && !stoppedUnexpectedly
        )

        styleStatusChip(tvPermOverlayBadge, if (states[0].second) "✓ Granted" else "! Fix", states[0].second)
        styleStatusChip(tvPermA11yBadge, if (states[1].second) "✓ Granted" else "! Fix", states[1].second)
        styleStatusChip(tvPermWriteBadge, if (states[2].second) "✓ Granted" else "! Fix", states[2].second)
        styleStatusChip(tvPermNotifBadge, if (states[3].second) "✓ Granted" else "! Fix", states[3].second)
        styleStatusChip(tvPermBatteryBadge, if (states[4].second) "✓ Unrestricted" else "! Fix", states[4].second)
        styleStatusChip(tvPermAutostartBadge, if (states[5].second) "✓ Confirmed" else "! Configure", states[5].second)

        updatePermissionsCollapseState(allHealthy && !stoppedUnexpectedly)
    }

    private fun updatePermissionsCollapseState(allHealthyOverride: Boolean? = null) {
        val stoppedUnexpectedly = FloatingVolumeService.isStoppedUnexpectedly(activity, prefs)
        val allHealthy = allHealthyOverride ?: ((readPermissionsState().count { it.second } == 6) && !stoppedUnexpectedly)
        val expanded = !allHealthy || userExpandedPermissions || activeQuery.isNotEmpty()
        layoutMorePermHealthBody?.visibility = if (expanded) View.VISIBLE else View.GONE
        tvMorePermHealthChevron?.text = if (expanded) "▴" else "▾"
    }

    private fun bindPowerTools() {
        val clipJson = prefs.getString(FloatingVolumeService.KEY_CLIPBOARD_VAULT_JSON, "[]") ?: "[]"
        val clipCount = runCatching { JSONArray(clipJson).length() }.getOrDefault(0)
        val clipEnabled = prefs.getBoolean(FloatingVolumeService.KEY_CLIPBOARD_VAULT_ENABLED, false)
        tvMorePowerClipboardCount?.text = if (clipEnabled) "$clipCount clips ›" else "Off ›"

        val assistiveOn = prefs.getBoolean(FloatingVolumeService.KEY_ASSISTIVE_MENU_ENABLED, false)
        val actionsCsv = prefs.getString(
            FloatingVolumeService.KEY_ASSISTIVE_ACTIONS,
            FloatingVolumeService.DEFAULT_ASSISTIVE_ACTIONS
        ).orEmpty()
        val tileCount = actionsCsv.split(",").count { it.trim().isNotEmpty() }
        tvMorePowerAssistiveStatus?.text = if (assistiveOn) "$tileCount tiles ›" else "Off ›"

        val smartShotOn = prefs.getBoolean(
            SmartScreenshotController.KEY_SMART_SHOT_ENABLED,
            SmartScreenshotController.DEFAULT_ENABLED
        )
        val rawMode = prefs.getString(
            SmartScreenshotController.KEY_DEFAULT_MODE,
            SmartScreenshotController.DEFAULT_MODE
        ) ?: SmartScreenshotController.DEFAULT_MODE
        val modeLabel = when (rawMode) {
            SmartScreenshotController.MODE_OVAL -> "Oval"
            SmartScreenshotController.MODE_LASSO -> "Lasso"
            SmartScreenshotController.MODE_POLYGON -> "Pin"
            SmartScreenshotController.MODE_MULTI -> "Multi"
            else -> "Rect"
        }
        tvMorePowerSmartShotStatus?.text = "$modeLabel · ${if (smartShotOn) "On" else "Off"} ›"

        val guardOn = HeadphoneSafetyGuard.isEnabled(prefs)
        val guardRem = HeadphoneSafetyGuard.getReminderMinutes(prefs)
        tvMoreScentHeadphoneGuard?.text = if (guardOn) {
            "${HeadphoneSafetyGuard.getCeilingPct(prefs)}% · ${if (guardRem > 0) "${guardRem}m" else "Off"} ›"
        } else {
            "Off ›"
        }
        val histOn = VolumeHistoryStore.isEnabled(prefs)
        val histCount = VolumeHistoryStore.getCount(activity)
        tvMoreScentVolumeHistory?.text = if (histOn) "$histCount events ›" else "Paused ›"
        val crashCount = runCatching { CrashLogStore.readLogs(activity).size }.getOrDefault(0)
        tvMoreCrashLogsBadge?.text = if (crashCount > 0) "$crashCount / 3 ›" else "0 / 3 ›"
    }

    fun refreshRagCountAsync() {
        if (isDetached) return
        bgExecutor.execute {
            val count = runCatching {
                AsmChatRagStore(activity.applicationContext).getDocumentCount()
            }.getOrDefault(0)
            mainHandler.post {
                if (isDetached || activity.isFinishing || activity.isDestroyed) return@post
                tvMorePowerRagCount?.text = "$count / ${AsmChatRagStore.MAX_RAG_DOCUMENTS} ›"
            }
        }
    }

    // Guard #8: Unified RAG Memory Manager bottom sheet reading/writing AsmChatRagStore directly
    private fun showRagMemoryManagerSheet() {
        if (isDetached || activity.isFinishing || activity.isDestroyed) return
        ragManagerDialog?.dismiss()

        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val dark = isDarkTheme

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(20))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(if (dark) "#0E0E12" else "#FFFFFF"))
                cornerRadii = floatArrayOf(
                    dp(20).toFloat(), dp(20).toFloat(),
                    dp(20).toFloat(), dp(20).toFloat(),
                    0f, 0f, 0f, 0f
                )
                setStroke(dp(1), Color.parseColor(if (dark) "#1F1F29" else "#E2E8F0"))
            }
        }
        val baseBottom = dp(20)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val navBar = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            v.setPadding(dp(20), dp(16), dp(20), baseBottom + navBar)
            insets
        }

        val handleBar = View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(12)
            }
            background = GradientDrawable().apply {
                setColor(Color.parseColor(if (dark) "#2E2E3A" else "#CBD5E1"))
                cornerRadius = dp(2).toFloat()
            }
        }
        root.addView(handleBar)

        val title = TextView(activity).apply {
            text = "RAG Memory Manager"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.parseColor(if (dark) "#F5F7FA" else "#0F172A"))
        }
        root.addView(title)

        val subtitle = TextView(activity).apply {
            text = "Loading saved offline memories…"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor(if (dark) "#8A8A98" else "#64748B"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(2)
                bottomMargin = dp(12)
            }
        }
        root.addView(subtitle)

        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(280)
            )
        }
        val listBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(listBox)
        root.addView(scroll)

        val btnClearAll = Button(activity).apply {
            text = "Clear All Memories"
            isAllCaps = false
            minHeight = dp(48)
            minimumHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(Color.parseColor("#FF5A5F"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(if (dark) "#1E1216" else "#FEF2F2"))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.parseColor("#FF5A5F"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(48)
            ).apply { topMargin = dp(12) }
        }
        root.addView(btnClearAll)

        fun reloadList() {
            bgExecutor.execute {
                val store = AsmChatRagStore(activity.applicationContext)
                val docs = runCatching { store.listRagDocuments() }.getOrDefault(emptyList())
                mainHandler.post {
                    if (isDetached || activity.isFinishing || activity.isDestroyed || !dialog.isShowing) return@post
                    subtitle.text = "${docs.size} / ${AsmChatRagStore.MAX_RAG_DOCUMENTS} indexed documents · Toggle retrieval or delete"
                    listBox.removeAllViews()
                    btnClearAll.visibility = if (docs.isEmpty()) View.GONE else View.VISIBLE

                    if (docs.isEmpty()) {
                        val empty = TextView(activity).apply {
                            text = "No saved memories yet. Import text files in Offline Chat or save screen captures to build your local knowledge base."
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                            setTextColor(Color.parseColor(if (dark) "#8A8A98" else "#64748B"))
                            setPadding(dp(4), dp(20), dp(4), dp(20))
                        }
                        listBox.addView(empty)
                        return@post
                    }

                    docs.forEach { doc ->
                        val row = LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(12), dp(10), dp(10), dp(10))
                            background = GradientDrawable().apply {
                                setColor(Color.parseColor(if (dark) "#16161D" else "#F8FAFC"))
                                cornerRadius = dp(12).toFloat()
                                setStroke(dp(1), Color.parseColor(if (dark) "#242430" else "#E2E8F0"))
                            }
                            layoutParams = LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT
                            ).apply { bottomMargin = dp(8) }
                        }

                        val metaCol = LinearLayout(activity).apply {
                            orientation = LinearLayout.VERTICAL
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        }
                        val tvDocTitle = TextView(activity).apply {
                            text = doc.title.ifBlank { "Untitled Memory" }
                            maxLines = 1
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                            setTypeface(null, android.graphics.Typeface.BOLD)
                            setTextColor(Color.parseColor(if (dark) "#F2F2F5" else "#0F172A"))
                        }
                        val tvDocMeta = TextView(activity).apply {
                            text = "${doc.docType.uppercase(Locale.US)} · ${doc.chunkCount} chunks · ${doc.charCount} chars"
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                            setTextColor(Color.parseColor(if (dark) "#8A8A98" else "#64748B"))
                        }
                        metaCol.addView(tvDocTitle)
                        metaCol.addView(tvDocMeta)
                        row.addView(metaCol)

                        val toggle = Switch(activity).apply {
                            isChecked = doc.enabled
                            setOnCheckedChangeListener { _, checked ->
                                bgExecutor.execute {
                                    runCatching {
                                        AsmChatRagStore(activity.applicationContext).setDocumentEnabled(doc.id, checked)
                                    }
                                    mainHandler.post {
                                        if (!isDetached && !activity.isFinishing && !activity.isDestroyed) {
                                            onRagChanged()
                                        }
                                    }
                                }
                            }
                        }
                        row.addView(toggle)

                        val delBtn = TextView(activity).apply {
                            text = "✕"
                            gravity = Gravity.CENTER
                            minWidth = dp(48)
                            minHeight = dp(48)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                            setTextColor(Color.parseColor("#FF5A5F"))
                            setOnClickListener {
                                bgExecutor.execute {
                                    runCatching {
                                        AsmChatRagStore(activity.applicationContext).deleteRagDocument(doc.id)
                                    }
                                    mainHandler.post {
                                        if (!isDetached && !activity.isFinishing && !activity.isDestroyed) {
                                            onRagChanged()
                                            refreshRagCountAsync()
                                            reloadList()
                                        }
                                    }
                                }
                            }
                        }
                        row.addView(delBtn)
                        listBox.addView(row)
                    }
                }
            }
        }

        btnClearAll.setOnClickListener {
            FerriteDialogCompat.showDialog(
                context = activity,
                title = "Clear All RAG Memories?",
                message = "Permanently deletes all locally indexed documents and memory chunks.",
                positiveText = "Clear All",
                positiveDestructive = true,
                onPositive = {
                    bgExecutor.execute {
                        runCatching { AsmChatRagStore(activity.applicationContext).clearAllRagDocuments() }
                        mainHandler.post {
                            if (!isDetached && !activity.isFinishing && !activity.isDestroyed) {
                                Toast.makeText(activity, "All RAG memories cleared", Toast.LENGTH_SHORT).show()
                                onRagChanged()
                                onReloadSavedSettings()
                                refreshRagCountAsync()
                                reloadList()
                            }
                        }
                    }
                },
                negativeText = "Cancel",
                isDark = isDarkTheme,
                onDismissExtra = { activeDialogs.removeAll { !it.isShowing } }
            )?.let { activeDialogs.add(it) }
        }

        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        ragManagerDialog = dialog
        dialog.show()
        reloadList()
    }

    // Guard #5: Off-main RAG count + lifecycle guard for 1-Tap Copy Diagnostics
    private fun copyDiagnosticsAsync() {
        if (isDetached) return
        bgExecutor.execute {
            val ragStore = AsmChatRagStore(activity.applicationContext)
            val ragCount = runCatching { ragStore.getDocumentCount() }.getOrDefault(0)
            val coreFactsCount = runCatching { ragStore.getCoreFactCount() }.getOrDefault(0)
            val vaultCount = runCatching { ragStore.getClipboardVaultCount() }.getOrDefault(0)
            val ftsLabel = runCatching { ragStore.getFtsEngineLabel() }.getOrDefault("BM25+RRF")
            mainHandler.post {
                if (isDetached || activity.isFinishing || activity.isDestroyed) return@post
                val snap = AsmModelOrchestrator.getInstance(activity.applicationContext).getSnapshot()
                val perms = readPermissionsState()
                val permSummary = perms.joinToString(", ") { "${it.first}=${if (it.second) "OK" else "MISSING"}" }
                val versionName = runCatching {
                    val pm = activity.packageManager
                    val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        pm.getPackageInfo(activity.packageName, PackageManager.PackageInfoFlags.of(0L))
                    } else {
                        @Suppress("DEPRECATION")
                        pm.getPackageInfo(activity.packageName, 0)
                    }
                    info.versionName ?: BuildConfig.VERSION_NAME
                }.getOrDefault(BuildConfig.VERSION_NAME)
                val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val pm = activity.getSystemService(Context.POWER_SERVICE) as? PowerManager
                    pm?.currentThermalStatus?.toString() ?: "0"
                } else "n/a"

                val report = buildString {
                    appendLine("Ferrite ${BuildConfig.EDITION_NAME} v$versionName (Build ${BuildConfig.VERSION_CODE})")
                    appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (API ${Build.VERSION.SDK_INT})")
                    appendLine("Service Running: ${FloatingVolumeService.isInstanceRunning}")
                    appendLine("Edge Handle: ${prefs.getBoolean(FloatingVolumeService.KEY_EDGE_HANDLE_ENABLED, true)} | Custom Panel: ${prefs.getBoolean(FloatingVolumeService.KEY_CUSTOM_PANEL_ENABLED, true)}")
                    appendLine("AI Runtime: ${snap.status} | Model: ${snap.activeModelName ?: "none"} | Backend: ${snap.backendLabel}")
                    appendLine("RAM: free=${snap.freeOsRamMb}MB / total=${snap.totalOsRamMb}MB | ceiling=${snap.ramCeilingMb}MB | thermal=$thermal")
                    appendLine("RAG Memories: $ragCount / ${AsmChatRagStore.MAX_RAG_DOCUMENTS} | Core Facts: $coreFactsCount | Vault Clips: $vaultCount | Search: $ftsLabel")
                    // Wave 2 Guard #3: Redacted MCP summary (mcp_bearer_token is NEVER printed)
                    appendLine(LocalMcpBridgeClient.redactedDiagnosticsSummary(prefs))
                    appendLine("Permissions: $permSummary")
                }

                val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("FloatingVolume Diagnostics", report))
                Toast.makeText(activity, "Diagnostics copied to clipboard", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun styleStatusChip(tv: TextView?, label: String, ok: Boolean) {
        if (tv == null) return
        tv.text = label
        val bgHex = when {
            ok && isDarkTheme -> "#132229"
            ok -> "#ECFEFF"
            isDarkTheme -> "#24171A"
            else -> "#FEF2F2"
        }
        val strokeHex = if (ok) (if (isDarkTheme) "#1E3A47" else "#A5F3FC") else (if (isDarkTheme) "#4C1D24" else "#FECACA")
        val textHex = if (ok) (if (isDarkTheme) "#00E5FF" else "#0E7490") else (if (isDarkTheme) "#FCA5A5" else "#B91C1C")
        tv.setTextColor(Color.parseColor(textHex))
        tv.background = GradientDrawable().apply {
            setColor(Color.parseColor(bgHex))
            cornerRadius = dp(99).toFloat()
            setStroke(dp(1), Color.parseColor(strokeHex))
        }
    }

    fun detach() {
        isDetached = true
        runCatching { prefs.unregisterOnSharedPreferenceChangeListener(prefListener) }
        runCatching { ragManagerDialog?.dismiss() }
        ragManagerDialog = null
        activeDialogs.forEach { d -> runCatching { if (d.isShowing) d.dismiss() } }
        activeDialogs.clear()
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { bgExecutor.shutdownNow() }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), activity.resources.displayMetrics).toInt()
}
