package com.example.floatingvolume

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Dual-mode per-app cache cleaner sheet:
 * 1) UID 2000 Fast Mode (when DaemonTransportClient is connected via Detached Daemon or Wireless ADB):
 *    - Measures /data free space via StatFs before/after "pm trim-caches 999999999999"
 *    - Optional checkbox to clear child contents strictly under validated
 *      /storage/emulated/0/Android/data/<valid_pkg>/cache/ (never files/, never root Android/data)
 * 2) Accessibility Auto-Cleaner Mode (works with zero ADB/root):
 *    - Enumerates launchable apps via existing <queries> (ACTION_MAIN + CATEGORY_LAUNCHER)
 *    - Mutually exclusive lock on FloatingAccessibilityService (pauses concurrent agent UI actions)
 *    - Hard safety denylist on text, contentDescription, AND viewIdResourceName
 *    - Fast-skips disabled "Clear cache" buttons (0 B) and enforces 6-8s per-app timeout
 */
class CacheCleanerController(
    private val activity: Activity,
    private val prefs: SharedPreferences,
    private val isDarkThemeProvider: () -> Boolean,
    private val transportClientProvider: () -> DaemonTransportClient?,
    private val registerDialog: (Dialog) -> Unit = {},
    private val unregisterDialog: (Dialog) -> Unit = {}
) {

    enum class CacheNodeDecision {
        DENIED,
        MATCH_SKIP_DISABLED,
        MATCH_CLICK,
        NO_MATCH
    }

    data class LaunchableApp(
        val packageName: String,
        val label: String
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val workerExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "FerriteCacheCleaner").apply { isDaemon = true }
    }
    private val isRunning = AtomicBoolean(false)
    private val stopRequested = AtomicBoolean(false)
    private val isDetached = AtomicBoolean(false)
    private var activeSheet: Dialog? = null
    private var activeExclusionsDialog: Dialog? = null

    private var tvModeBadge: TextView? = null
    private var tvStatus: TextView? = null
    private var tvMetrics: TextView? = null
    private var progressBar: ProgressBar? = null
    private var cbExternalCache: CheckBox? = null
    private var btnFastClean: Button? = null
    private var btnA11yClean: Button? = null
    private var btnStop: Button? = null
    private var btnExclusions: Button? = null

    fun showSheet() {
        if (isDetached.get() || activity.isFinishing || activity.isDestroyed) return
        activeSheet?.let { existing ->
            if (existing.isShowing) {
                refreshSheetState()
                return
            }
        }
        val dark = isDarkThemeProvider()
        val bgHex = if (dark) "#0E0E12" else "#FFFFFF"
        val strokeHex = if (dark) "#23232E" else "#CBD5E1"
        val subBg = if (dark) "#16161D" else "#F1F5F9"
        val subStroke = if (dark) "#262D40" else "#CBD5E1"
        val textPrimary = Color.parseColor(if (dark) "#F2F2F5" else "#0F172A")
        val textMuted = Color.parseColor(if (dark) "#8A8A98" else "#475569")

        val dialog = Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setCancelable(true)
        }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
            background = makeRoundedBg(bgHex, strokeHex, 18f)
        }

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(TextView(activity).apply {
            text = "Dual-Mode Cache Cleaner"
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTypeface(null, Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val closeBtn = makeButton("Close", dark, primary = false, danger = false) {
            dialog.dismiss()
        }
        headerRow.addView(closeBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(headerRow)

        tvModeBadge = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(dp(10), dp(5), dp(10), dp(5))
        }
        root.addView(tvModeBadge, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })

        val summaryCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = makeRoundedBg(subBg, subStroke, 12f)
        }
        tvStatus = TextView(activity).apply {
            text = "Ready. Safe guard blocks Clear data / Clear storage / Uninstall actions."
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        }
        summaryCard.addView(tvStatus)

        tvMetrics = TextView(activity).apply {
            text = "0 / 0  |  Cleared: 0  |  Skipped: 0"
            setTextColor(textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(0, dp(6), 0, 0)
        }
        summaryCard.addView(tvMetrics)

        progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = false
            max = 100
            progress = 0
            visibility = View.GONE
        }
        summaryCard.addView(progressBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8)
        })
        root.addView(summaryCard, matchWrap(top = dp(12)))

        cbExternalCache = CheckBox(activity).apply {
            text = "Also clear external Android/data/<pkg>/cache/ contents (UID 2000 Fast Mode)"
            isChecked = prefs.getBoolean(PREF_CLEAN_EXTERNAL_CACHE, false)
            minHeight = dp(48)
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean(PREF_CLEAN_EXTERNAL_CACHE, checked).apply()
            }
        }
        root.addView(cbExternalCache, matchWrap(top = dp(10)))

        btnFastClean = makeButton("Fast Clean (UID 2000)", dark, primary = true, danger = false) {
            startUid2000FastClean()
        }
        root.addView(btnFastClean, matchWrap(top = dp(8)))

        btnA11yClean = makeButton("Accessibility Auto-Clean (No ADB)", dark, primary = false, danger = false) {
            startAccessibilityClean()
        }
        root.addView(btnA11yClean, matchWrap(top = dp(8)))

        val actionRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        btnExclusions = makeButton("Exclusions", dark, primary = false, danger = false) {
            showExclusionsDialog()
        }
        btnStop = makeButton("Stop", dark, primary = false, danger = true) {
            requestStop("Stopping after current step…")
        }
        actionRow.addView(btnExclusions, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        actionRow.addView(btnStop, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(actionRow, matchWrap(top = dp(8)))

        val safetyNote = TextView(activity).apply {
            text = "Excludes Ferrite automatically. Uses existing launcher query visibility without QUERY_ALL_PACKAGES. Accessibility mode skips unfamiliar OEM layouts after 7s."
            setTextColor(textMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(0, dp(10), 0, 0)
        }
        root.addView(safetyNote)

        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout((activity.resources.displayMetrics.widthPixels * 0.94f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        dialog.setOnDismissListener {
            if (activeSheet === dialog) activeSheet = null
            unregisterDialog(dialog)
        }
        activeSheet = dialog
        registerDialog(dialog)
        refreshSheetState()
        runCatching { dialog.show() }
    }

    fun requestStop(statusMsg: String = "Stopped.") {
        stopRequested.set(true)
        FloatingAccessibilityService.releaseCacheCleanerMode()
        mainHandler.post {
            if (!isDetached.get()) {
                tvStatus?.text = statusMsg
                refreshSheetState()
            }
        }
    }

    fun detach() {
        isDetached.set(true)
        stopRequested.set(true)
        FloatingAccessibilityService.releaseCacheCleanerMode()
        runCatching { if (activeExclusionsDialog?.isShowing == true) activeExclusionsDialog?.dismiss() }
        activeExclusionsDialog = null
        runCatching { if (activeSheet?.isShowing == true) activeSheet?.dismiss() }
        activeSheet = null
        runCatching { workerExecutor.shutdownNow() }
    }

    private fun refreshSheetState() {
        val dark = isDarkThemeProvider()
        val transport = transportClientProvider()
        val uid2000Ready = transport?.isConnected() == true
        val a11yReady = FloatingAccessibilityService.isConnected()
        val running = isRunning.get()
        val exclCount = loadExcludedPackages().size

        tvModeBadge?.apply {
            val modeText = when {
                running -> "RUNNING"
                uid2000Ready && a11yReady -> "UID 2000 READY  •  A11Y READY"
                uid2000Ready -> "UID 2000 FAST MODE READY"
                a11yReady -> "ACCESSIBILITY MODE READY"
                else -> "CONNECT ADB OR ENABLE ACCESSIBILITY"
            }
            text = modeText
            val bgHex = when {
                running -> if (dark) "#1D2433" else "#DBEAFE"
                uid2000Ready -> if (dark) "#0B2926" else "#CCFBF1"
                a11yReady -> if (dark) "#132229" else "#E0F2FE"
                else -> if (dark) "#231B12" else "#FEF3C7"
            }
            val strokeHex = when {
                running -> "#3B82F6"
                uid2000Ready -> "#14B8A6"
                a11yReady -> "#0284C7"
                else -> "#F59E0B"
            }
            val txtHex = when {
                running -> if (dark) "#93C5FD" else "#1D4ED8"
                uid2000Ready -> if (dark) "#5EEAD4" else "#0F766E"
                a11yReady -> if (dark) "#38BDF8" else "#0369A1"
                else -> if (dark) "#FCD34D" else "#92400E"
            }
            background = makeRoundedBg(bgHex, strokeHex, 99f)
            setTextColor(Color.parseColor(txtHex))
        }

        btnFastClean?.isEnabled = !running && uid2000Ready
        btnFastClean?.alpha = if (!running && uid2000Ready) 1f else 0.5f
        btnA11yClean?.isEnabled = !running
        btnA11yClean?.alpha = if (!running) 1f else 0.5f
        btnA11yClean?.text = if (a11yReady) "Accessibility Auto-Clean (No ADB)" else "Open Accessibility Settings"
        btnStop?.isEnabled = running
        btnStop?.alpha = if (running) 1f else 0.45f
        btnExclusions?.isEnabled = !running
        btnExclusions?.text = "Exclusions ($exclCount)"
        cbExternalCache?.isEnabled = !running
    }

    private fun startUid2000FastClean() {
        val transport = transportClientProvider()
        if (transport == null || !transport.isConnected()) {
            Toast.makeText(activity, "Connect UID 2000 engine first", Toast.LENGTH_SHORT).show()
            return
        }
        if (!isRunning.compareAndSet(false, true)) return
        stopRequested.set(false)
        val cleanExternal = cbExternalCache?.isChecked == true

        mainHandler.post {
            progressBar?.visibility = View.VISIBLE
            progressBar?.isIndeterminate = true
            tvStatus?.text = "Measuring /data free space & trimming app caches…"
            tvMetrics?.text = "Mode: UID 2000  |  pm trim-caches"
            refreshSheetState()
        }

        workerExecutor.execute {
            try {
                val beforeFree = queryDataAvailableBytes()
                val trimRes = transport.executeShellV2(
                    command = "pm trim-caches 999999999999",
                    timeoutMs = 60_000L,
                    cancelledFlag = stopRequested
                )
                var extCleanedCount = 0
                var extSkippedCount = 0
                if (cleanExternal && !stopRequested.get()) {
                    val excluded = loadExcludedPackages()
                    val apps = queryLaunchableApps().filter { it.packageName !in excluded }
                    val total = apps.size
                    apps.forEachIndexed { idx, app ->
                        if (stopRequested.get()) return@forEachIndexed
                        val cacheDir = "/storage/emulated/0/Android/data/${app.packageName}/cache"
                        if (!isSafeExternalCacheDirPath(cacheDir, app.packageName)) {
                            extSkippedCount++
                            return@forEachIndexed
                        }
                        mainHandler.post {
                            if (!isDetached.get()) {
                                progressBar?.isIndeterminate = false
                                progressBar?.max = maxOf(1, total)
                                progressBar?.progress = idx + 1
                                tvStatus?.text = "Trimming external cache: ${app.label}"
                                tvMetrics?.text = "${idx + 1} / $total  |  Cleared: $extCleanedCount  |  Skipped: $extSkippedCount"
                            }
                        }
                        val quoted = LocalAdbEngine.shellSingleQuote(cacheDir)
                        val cmd = "if [ -d $quoted ]; then find $quoted -mindepth 1 -maxdepth 1 -exec rm -rf {} +; fi"
                        val r = transport.executeShellV2(cmd, timeoutMs = 10_000L, cancelledFlag = stopRequested)
                        if (r.exitCode == 0) extCleanedCount++ else extSkippedCount++
                    }
                }
                val afterFree = queryDataAvailableBytes()
                val reclaimed = (afterFree - beforeFree).coerceAtLeast(0L)
                val statusMsg = when {
                    stopRequested.get() -> "Fast clean stopped. Reclaimed ~${formatBytes(reclaimed)} so far."
                    trimRes.exitCode != 0 -> "pm trim-caches failed: ${trimRes.stderr.ifBlank { trimRes.errorMessage ?: "exit ${trimRes.exitCode}" }}"
                    cleanExternal -> "Done. Reclaimed ${formatBytes(reclaimed)} (external cache dirs processed: $extCleanedCount, skipped: $extSkippedCount)."
                    reclaimed > 0L -> "Done. Reclaimed ${formatBytes(reclaimed)} on /data."
                    else -> "Done. /data free delta: 0 B (caches were already trimmed or reclaimed lazily)."
                }
                mainHandler.post {
                    if (!isDetached.get()) {
                        progressBar?.isIndeterminate = false
                        progressBar?.progress = progressBar?.max ?: 100
                        tvStatus?.text = statusMsg
                        tvMetrics?.text = "Before: ${formatBytes(beforeFree)}  |  After: ${formatBytes(afterFree)}  |  +${formatBytes(reclaimed)}"
                    }
                }
            } catch (t: Throwable) {
                mainHandler.post {
                    if (!isDetached.get()) {
                        tvStatus?.text = "Fast clean error: ${t.message ?: t.javaClass.simpleName}"
                    }
                }
            } finally {
                isRunning.set(false)
                mainHandler.post {
                    if (!isDetached.get()) {
                        progressBar?.visibility = View.GONE
                        refreshSheetState()
                    }
                }
            }
        }
    }

    private fun startAccessibilityClean() {
        if (!FloatingAccessibilityService.isConnected()) {
            runCatching {
                activity.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }.onFailure {
                Toast.makeText(activity, "Open Accessibility Settings manually", Toast.LENGTH_SHORT).show()
            }
            return
        }
        if (!FloatingAccessibilityService.tryAcquireCacheCleanerMode()) {
            Toast.makeText(activity, "Cache Cleaner is already active", Toast.LENGTH_SHORT).show()
            return
        }
        if (!isRunning.compareAndSet(false, true)) {
            FloatingAccessibilityService.releaseCacheCleanerMode()
            return
        }
        stopRequested.set(false)
        val excluded = loadExcludedPackages()
        val apps = queryLaunchableApps().filter { it.packageName !in excluded }
        if (apps.isEmpty()) {
            isRunning.set(false)
            FloatingAccessibilityService.releaseCacheCleanerMode()
            tvStatus?.text = "No eligible launchable apps left after exclusions."
            refreshSheetState()
            return
        }

        mainHandler.post {
            progressBar?.visibility = View.VISIBLE
            progressBar?.isIndeterminate = false
            progressBar?.max = apps.size
            progressBar?.progress = 0
            tvStatus?.text = "Starting Accessibility Auto-Clean (${apps.size} apps)…"
            tvMetrics?.text = "0 / ${apps.size}  |  Cleared: 0  |  Skipped: 0  |  Timed out: 0"
            refreshSheetState()
        }

        workerExecutor.execute {
            var cleared = 0
            var skipped = 0
            var timedOut = 0
            try {
                for ((index, app) in apps.withIndex()) {
                    if (stopRequested.get() || isDetached.get()) break
                    if (!FloatingAccessibilityService.isConnected()) break

                    mainHandler.post {
                        if (!isDetached.get()) {
                            progressBar?.progress = index + 1
                            tvStatus?.text = "Cleaning: ${app.label} (${app.packageName})"
                            tvMetrics?.text = "${index + 1} / ${apps.size}  |  Cleared: $cleared  |  Skipped: $skipped  |  Timed out: $timedOut"
                        }
                    }

                    FloatingAccessibilityService.setCacheCleanerTargetPackage(app.packageName)
                    val launched = runCatching {
                        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = Uri.fromParts("package", app.packageName, null)
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        }
                        activity.startActivity(intent)
                        true
                    }.getOrDefault(false)

                    if (!launched) {
                        skipped++
                        continue
                    }

                    val appStartMs = System.currentTimeMillis()
                    var storageOpened = false
                    var cacheClicked = false
                    var appDone = false

                    fun waitInterruptibly(delayMs: Long): Boolean {
                        if (stopRequested.get() || isDetached.get()) return false
                        val latch = java.util.concurrent.CountDownLatch(1)
                        val poller = mainHandler
                        val check = object : Runnable {
                            override fun run() {
                                if (stopRequested.get() || isDetached.get()) {
                                    latch.countDown()
                                } else {
                                    poller.postDelayed(this, 60L)
                                }
                            }
                        }
                        poller.post(check)
                        return try {
                            latch.await(delayMs, java.util.concurrent.TimeUnit.MILLISECONDS)
                            !stopRequested.get() && !isDetached.get()
                        } catch (_: InterruptedException) {
                            false
                        } finally {
                            poller.removeCallbacks(check)
                        }
                    }

                    while (!stopRequested.get() && !isDetached.get() && !appDone) {
                        val nowMs = System.currentTimeMillis()
                        if (isPerAppTimeoutReached(appStartMs, nowMs, PER_APP_TIMEOUT_MS)) {
                            timedOut++
                            appDone = true
                            break
                        }
                        if (!waitInterruptibly(350L)) break

                        val stage = if (!storageOpened) {
                            STAGE_NEED_STORAGE
                        } else if (!cacheClicked) {
                            STAGE_NEED_CLEAR_CACHE
                        } else {
                            STAGE_NEED_CONFIRM
                        }
                        val result = FloatingAccessibilityService.stepCacheCleanerUi(stage)
                        when (result) {
                            STEP_OPENED_STORAGE -> {
                                storageOpened = true
                                if (!waitInterruptibly(300L)) break
                            }
                            STEP_CLICKED_CACHE -> {
                                cacheClicked = true
                                cleared++
                                if (!waitInterruptibly(450L)) break
                                // Confirm dialog if one pops up; otherwise finish cleanly
                                val confirmStep = FloatingAccessibilityService.stepCacheCleanerUi(STAGE_NEED_CONFIRM)
                                if (confirmStep == STEP_CONFIRMED_DIALOG) {
                                    if (!waitInterruptibly(250L)) break
                                }
                                appDone = true
                            }
                            STEP_SKIPPED_DISABLED -> {
                                skipped++
                                appDone = true
                            }
                            STEP_CONFIRMED_DIALOG -> {
                                appDone = true
                            }
                            STEP_SCROLLED -> {
                                if (!waitInterruptibly(250L)) break
                            }
                            STEP_UNAVAILABLE -> {
                                break
                            }
                        }
                    }
                }
                val finalSummary = if (stopRequested.get()) {
                    "Stopped. Cleared: $cleared  |  Skipped: $skipped  |  Timed out: $timedOut"
                } else {
                    "Finished. Cleared: $cleared  |  Skipped: $skipped  |  Timed out: $timedOut"
                }
                mainHandler.post {
                    if (!isDetached.get()) {
                        tvStatus?.text = finalSummary
                        tvMetrics?.text = "${minOf(apps.size, cleared + skipped + timedOut)} / ${apps.size}  |  Cleared: $cleared  |  Skipped: $skipped  |  Timed out: $timedOut"
                        runCatching {
                            val returnIntent = Intent(activity, MainActivity::class.java).apply {
                                addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                            }
                            activity.startActivity(returnIntent)
                        }
                    }
                }
            } finally {
                FloatingAccessibilityService.clearCacheCleanerTargetPackage()
                FloatingAccessibilityService.releaseCacheCleanerMode()
                isRunning.set(false)
                mainHandler.post {
                    if (!isDetached.get()) {
                        progressBar?.visibility = View.GONE
                        refreshSheetState()
                    }
                }
            }
        }
    }

    private fun showExclusionsDialog() {
        val dark = isDarkThemeProvider()
        val apps = queryLaunchableApps()
        val excluded = loadExcludedPackages().toMutableSet()
        val dialog = Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setCancelable(true)
        }
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = makeRoundedBg(if (dark) "#0E0E12" else "#FFFFFF", if (dark) "#23232E" else "#CBD5E1", 16f)
        }
        root.addView(TextView(activity).apply {
            text = "Excluded Apps"
            setTextColor(Color.parseColor(if (dark) "#F2F2F5" else "#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(null, Typeface.BOLD)
        })
        root.addView(TextView(activity).apply {
            text = "Ferrite is always excluded. Checked apps are skipped in both Fast Mode external cache cleanup and Accessibility Auto-Clean."
            setTextColor(Color.parseColor(if (dark) "#8A8A98" else "#475569"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(4), 0, dp(8))
        })

        val etSearch = EditText(activity).apply {
            hint = "Filter apps…"
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.parseColor(if (dark) "#F2F2F5" else "#0F172A"))
            setHintTextColor(Color.parseColor(if (dark) "#8A8A98" else "#64748B"))
            background = makeRoundedBg(if (dark) "#121217" else "#F8FAFC", if (dark) "#262D40" else "#CBD5E1", 10f)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        root.addView(etSearch, matchWrap(bottom = dp(8)))

        val listContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(300))
            addView(listContainer)
        }
        root.addView(scroll)

        fun render(query: String) {
            listContainer.removeAllViews()
            val q = query.trim().lowercase(Locale.ROOT)
            val filtered = apps.filter { q.isEmpty() || it.label.lowercase(Locale.ROOT).contains(q) || it.packageName.lowercase(Locale.ROOT).contains(q) }
            filtered.forEach { app ->
                val isSelf = app.packageName == activity.packageName
                val cb = CheckBox(activity).apply {
                    text = if (isSelf) "${app.label} (Ferrite — locked)" else "${app.label}\n${app.packageName}"
                    isEnabled = !isSelf
                    isChecked = isSelf || app.packageName in excluded
                    minHeight = dp(48)
                    setTextColor(Color.parseColor(if (dark) "#F2F2F5" else "#0F172A"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setOnCheckedChangeListener { _, checked ->
                        if (isSelf) return@setOnCheckedChangeListener
                        if (checked) excluded.add(app.packageName) else excluded.remove(app.packageName)
                    }
                }
                listContainer.addView(cb, matchWrap(bottom = dp(2)))
            }
        }
        render("")
        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) { render(s?.toString().orEmpty()) }
        })

        val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val btnCancel = makeButton("Cancel", dark, primary = false, danger = false) { dialog.dismiss() }
        val btnSave = makeButton("Save", dark, primary = true, danger = false) {
            saveExcludedPackages(excluded)
            dialog.dismiss()
            refreshSheetState()
        }
        row.addView(btnCancel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        row.addView(btnSave, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(row, matchWrap(top = dp(10)))

        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout((activity.resources.displayMetrics.widthPixels * 0.92f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        dialog.setOnDismissListener {
            if (activeExclusionsDialog === dialog) activeExclusionsDialog = null
            unregisterDialog(dialog)
        }
        activeExclusionsDialog = dialog
        registerDialog(dialog)
        runCatching { dialog.show() }
    }

    private fun queryLaunchableApps(): List<LaunchableApp> {
        val pm = activity.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching {
            FerritePlatformCompat.queryIntentActivitiesCompat(pm, intent, PackageManager.MATCH_DEFAULT_ONLY.toLong())
        }.getOrDefault(emptyList())
        val map = LinkedHashMap<String, LaunchableApp>()
        for (ri in resolved) {
            val pkgName = ri.activityInfo?.packageName?.trim().orEmpty()
            if (pkgName.isEmpty() || !LocalAdbEngine.validatePackageName(pkgName)) continue
            if (!map.containsKey(pkgName)) {
                val label = runCatching { ri.loadLabel(pm).toString() }.getOrDefault(pkgName).ifBlank { pkgName }
                map[pkgName] = LaunchableApp(pkgName, label)
            }
        }
        return map.values.sortedBy { it.label.lowercase(Locale.ROOT) }
    }

    private fun loadExcludedPackages(): Set<String> {
        val raw = prefs.getStringSet(PREF_EXCLUDED_PKGS, emptySet()) ?: emptySet()
        return normalizeExclusionSet(raw, activity.packageName)
    }

    private fun saveExcludedPackages(pkgs: Set<String>) {
        val normalized = normalizeExclusionSet(pkgs, activity.packageName)
        prefs.edit().putStringSet(PREF_EXCLUDED_PKGS, normalized).apply()
    }

    private fun queryDataAvailableBytes(): Long = runCatching {
        StatFs(Environment.getDataDirectory().absolutePath).availableBytes
    }.getOrDefault(0L)

    private fun makeButton(label: String, dark: Boolean, primary: Boolean, danger: Boolean, onClick: () -> Unit): Button =
        Button(activity).apply {
            isAllCaps = false
            text = label
            minHeight = dp(48)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTypeface(null, Typeface.BOLD)
            val fill = when {
                danger -> "#991B1B"
                primary -> "#2563EB"
                dark -> "#16161D"
                else -> "#F1F5F9"
            }
            val stroke = when {
                danger -> "#EF4444"
                primary -> "#3B82F6"
                dark -> "#262D40"
                else -> "#CBD5E1"
            }
            background = makeRoundedBg(fill, stroke, 10f)
            setTextColor(if (primary || danger) Color.WHITE else Color.parseColor(if (dark) "#F2F2F5" else "#0F172A"))
            setOnClickListener { onClick() }
        }

    private fun makeRoundedBg(fillHex: String, strokeHex: String, radiusDp: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * activity.resources.displayMetrics.density
            setColor(Color.parseColor(fillHex))
            setStroke(dp(1), Color.parseColor(strokeHex))
        }

    private fun matchWrap(top: Int = 0, bottom: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = top
            bottomMargin = bottom
        }

    private fun dp(v: Int): Int = (v * activity.resources.displayMetrics.density).toInt().coerceAtLeast(1)

    private fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        val kb = 1024.0
        val mb = kb * 1024.0
        val gb = mb * 1024.0
        return when {
            bytes >= gb -> String.format(Locale.US, "%.2f GB", bytes / gb)
            bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
            bytes >= kb -> String.format(Locale.US, "%.0f KB", bytes / kb)
            else -> "$bytes B"
        }
    }

    companion object {
        const val PREF_EXCLUDED_PKGS = "ferrite_cache_cleaner_excluded_pkgs"
        const val PREF_CLEAN_EXTERNAL_CACHE = "ferrite_cache_cleaner_external_enabled"

        const val PER_APP_TIMEOUT_MS = 7_000L
        const val MIN_TIMEOUT_MS = 6_000L
        const val MAX_TIMEOUT_MS = 8_000L

        const val STAGE_NEED_STORAGE = 1
        const val STAGE_NEED_CLEAR_CACHE = 2
        const val STAGE_NEED_CONFIRM = 3

        const val STEP_WAIT = 0
        const val STEP_OPENED_STORAGE = 1
        const val STEP_CLICKED_CACHE = 2
        const val STEP_SKIPPED_DISABLED = 3
        const val STEP_CONFIRMED_DIALOG = 4
        const val STEP_SCROLLED = 5
        const val STEP_UNAVAILABLE = -1

        private val PKG_NAME_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$")

        // Hard Safety Denylist: NEVER click any node matching these normalized tokens
        val HARD_DENYLIST_TOKENS: List<String> = listOf(
            "clear storage",
            "clear data",
            "clear all data",
            "clear_data",
            "clear_storage",
            "manage space",
            "manage_space",
            "delete data",
            "delete_data",
            "uninstall",
            "force stop",
            "force_stop",
            "wipe"
        )

        private val STORAGE_LABELS: List<String> = listOf(
            "storage & cache",
            "storage and cache",
            "storage usage",
            "storage",
            "almacenamiento y caché",
            "stockage et cache",
            "speicher und cache"
        )

        private val CLEAR_CACHE_LABELS: List<String> = listOf(
            "clear cache",
            "clean cache",
            "delete cache",
            "empty cache",
            "clear_cache",
            "borrar caché",
            "vider le cache",
            "cache leeren"
        )

        private val CONFIRM_BUTTON_LABELS: Set<String> = setOf(
            "ok", "clear", "clear cache", "confirm", "yes", "delete"
        )

        private fun normalizeField(raw: String?): String =
            raw?.trim()?.lowercase(Locale.ROOT)?.replace(Regex("\\s+"), " ").orEmpty()

        /**
         * Hard safety denylist check across text, contentDescription, AND viewIdResourceName.
         */
        fun isDeniedNode(
            text: String?,
            contentDescription: String?,
            viewIdResourceName: String?
        ): Boolean {
            val fields = listOf(
                normalizeField(text),
                normalizeField(contentDescription),
                normalizeField(viewIdResourceName)
            )
            return fields.any { f -> f.isNotEmpty() && HARD_DENYLIST_TOKENS.any { token -> f.contains(token) } }
        }

        /**
         * Matches AOSP / MIUI / HyperOS / OneUI "Storage" or "Storage & cache" entry rows.
         */
        fun isStorageEntryNode(
            text: String?,
            contentDescription: String?,
            viewIdResourceName: String?
        ): Boolean {
            if (isDeniedNode(text, contentDescription, viewIdResourceName)) return false
            val t = normalizeField(text)
            val d = normalizeField(contentDescription)
            val id = normalizeField(viewIdResourceName)
            return STORAGE_LABELS.any { label ->
                t == label || d == label || t.startsWith("$label ") || id.endsWith("/storage_settings") || id.endsWith("storage_button")
            }
        }

        /**
         * Evaluates whether a node is a safe "Clear cache" button, honoring the hard denylist
         * and fast-skipping disabled (0 B) buttons immediately.
         */
        fun classifyClearCacheCandidate(
            text: String?,
            contentDescription: String?,
            viewIdResourceName: String?,
            isEnabled: Boolean
        ): CacheNodeDecision {
            if (isDeniedNode(text, contentDescription, viewIdResourceName)) {
                return CacheNodeDecision.DENIED
            }
            val t = normalizeField(text)
            val d = normalizeField(contentDescription)
            val id = normalizeField(viewIdResourceName)
            val matched = CLEAR_CACHE_LABELS.any { label ->
                t == label || d == label || id.endsWith("/$label") || id.endsWith("clear_cache") || id.endsWith("button_clear_cache")
            }
            if (!matched) return CacheNodeDecision.NO_MATCH
            return if (isEnabled) CacheNodeDecision.MATCH_CLICK else CacheNodeDecision.MATCH_SKIP_DISABLED
        }

        /**
         * Confirmation dialog is safe ONLY if it explicitly mentions "cache" and does NOT
         * mention "data", "storage", or any hard denylist token.
         */
        fun isCacheConfirmDialogSafe(dialogText: String?): Boolean {
            val norm = normalizeField(dialogText)
            if (norm.isEmpty()) return false
            if (!norm.contains("cache")) return false
            if (norm.contains("data") || norm.contains("storage")) return false
            if (HARD_DENYLIST_TOKENS.any { norm.contains(it) }) return false
            return true
        }

        fun isSafeConfirmButton(
            buttonText: String?,
            contentDescription: String?,
            viewIdResourceName: String?,
            dialogText: String?
        ): Boolean {
            if (!isCacheConfirmDialogSafe(dialogText)) return false
            if (isDeniedNode(buttonText, contentDescription, viewIdResourceName)) return false
            val t = normalizeField(buttonText)
            val d = normalizeField(contentDescription)
            val id = normalizeField(viewIdResourceName)
            return t in CONFIRM_BUTTON_LABELS || d in CONFIRM_BUTTON_LABELS || id.endsWith("button1")
        }

        fun isPerAppTimeoutReached(
            appStartedAtMs: Long,
            nowMs: Long,
            timeoutMs: Long = PER_APP_TIMEOUT_MS
        ): Boolean {
            val bounded = timeoutMs.coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)
            return nowMs >= appStartedAtMs && (nowMs - appStartedAtMs) >= bounded
        }

        /**
         * Strictly validates /storage/emulated/0/Android/data/<valid_pkg>/cache
         * (rejecting files/, .., NUL, or root Android/data).
         */
        fun isSafeExternalCacheDirPath(rawPath: String?, expectedPackage: String? = null): Boolean {
            if (rawPath.isNullOrBlank() || rawPath.contains('\u0000') || rawPath.contains("..")) return false
            var p = rawPath.trim().replace(Regex("/{2,}"), "/").trimEnd('/')
            if (p.startsWith("/sdcard/")) p = "/storage/emulated/0/" + p.removePrefix("/sdcard/")
            if (p.startsWith("/storage/self/primary/")) p = "/storage/emulated/0/" + p.removePrefix("/storage/self/primary/")
            val prefix = "/storage/emulated/0/Android/data/"
            if (!p.startsWith(prefix)) return false
            val rest = p.removePrefix(prefix)
            val parts = rest.split('/')
            if (parts.size != 2) return false
            val pkgPart = parts[0]
            val leaf = parts[1]
            if (!PKG_NAME_REGEX.matches(pkgPart)) return false
            if (expectedPackage != null && pkgPart != expectedPackage) return false
            return leaf == "cache"
        }

        fun isSafeExternalCacheChildPath(rawPath: String?, expectedPackage: String? = null): Boolean {
            if (rawPath.isNullOrBlank() || rawPath.contains('\u0000') || rawPath.contains("..")) return false
            var p = rawPath.trim().replace(Regex("/{2,}"), "/").trimEnd('/')
            if (p.startsWith("/sdcard/")) p = "/storage/emulated/0/" + p.removePrefix("/sdcard/")
            if (p.startsWith("/storage/self/primary/")) p = "/storage/emulated/0/" + p.removePrefix("/storage/self/primary/")
            val prefix = "/storage/emulated/0/Android/data/"
            if (!p.startsWith(prefix)) return false
            val rest = p.removePrefix(prefix)
            val parts = rest.split('/')
            if (parts.size < 3) return false
            val pkgPart = parts[0]
            val leaf = parts[1]
            if (!PKG_NAME_REGEX.matches(pkgPart)) return false
            if (expectedPackage != null && pkgPart != expectedPackage) return false
            return leaf == "cache"
        }

        fun normalizeExclusionSet(raw: Collection<String>, ownPackageName: String): Set<String> {
            val out = LinkedHashSet<String>()
            if (PKG_NAME_REGEX.matches(ownPackageName)) out.add(ownPackageName)
            for (item in raw) {
                val trimmed = item.trim()
                if (PKG_NAME_REGEX.matches(trimmed)) out.add(trimmed)
            }
            return out
        }
    }
}
