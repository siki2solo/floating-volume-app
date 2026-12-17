package com.example.floatingvolume

import android.app.Activity
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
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
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONArray
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class AndroidToolboxController(
    private val activity: Activity,
    private val prefs: SharedPreferences
) {

    data class AppEntry(
        val packageName: String,
        val label: String
    )

    private data class ResolvedShortcut(
        val label: String,
        val intents: List<Intent>,
        val requiresDevEnabledCheck: Boolean = false
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AndroidToolboxIo").apply { isDaemon = true }
    }
    private val activeDialogs = CopyOnWriteArrayList<Dialog>()
    private val refreshQueued = AtomicBoolean(false)

    @Volatile
    private var isDetached = false

    @Volatile
    private var isDarkTheme: Boolean = prefs.getBoolean(FloatingVolumeService.KEY_DARK_THEME, true)

    @Volatile
    private var cachedInstalledCount: Int? = null

    @Volatile
    private var latestFavoriteEntries: List<AppEntry> = emptyList()

    // Bound More-tab views
    private var rowMoreToolboxLauncher: View? = null
    private var tvMoreToolboxLauncherBadge: TextView? = null
    private var tvMoreToolboxFavoritesEmpty: TextView? = null
    private var scrollMoreToolboxFavorites: HorizontalScrollView? = null
    private var layoutMoreToolboxFavoritesStrip: LinearLayout? = null
    private var layoutMoreToolboxShortcutsStrip: LinearLayout? = null

    // Launcher sheet views + transient low-RAM bounded icon cache
    private var launcherDialog: Dialog? = null
    private var launcherSheetRoot: LinearLayout? = null
    private var launcherHandleBar: View? = null
    private var launcherTitleView: TextView? = null
    private var launcherSubtitleView: TextView? = null
    private var launcherCloseBtn: TextView? = null
    private var launcherSearchInput: EditText? = null
    private var launcherListContainer: LinearLayout? = null
    private var launcherApps: List<AppEntry> = emptyList()
    private var launcherQuery: String = ""
    private val launcherIconCache = mutableMapOf<String, Drawable>()
    private val pendingIconLoads = mutableSetOf<String>()

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (!isDetached && (key == KEY_TOOLBOX_FAVORITES_JSON || key == FloatingVolumeService.KEY_DARK_THEME)) {
            if (key == FloatingVolumeService.KEY_DARK_THEME) {
                isDarkTheme = prefs.getBoolean(FloatingVolumeService.KEY_DARK_THEME, true)
            }
            postUiSafe { refresh() }
        }
    }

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

    fun attach() {
        isDetached = false
        isDarkTheme = prefs.getBoolean(FloatingVolumeService.KEY_DARK_THEME, true)

        rowMoreToolboxLauncher = activity.findViewById(R.id.rowMoreToolboxLauncher)
        tvMoreToolboxLauncherBadge = activity.findViewById(R.id.tvMoreToolboxLauncherBadge)
        tvMoreToolboxFavoritesEmpty = activity.findViewById(R.id.tvMoreToolboxFavoritesEmpty)
        scrollMoreToolboxFavorites = activity.findViewById(R.id.scrollMoreToolboxFavorites)
        layoutMoreToolboxFavoritesStrip = activity.findViewById(R.id.layoutMoreToolboxFavoritesStrip)
        layoutMoreToolboxShortcutsStrip = activity.findViewById(R.id.layoutMoreToolboxShortcutsStrip)

        rowMoreToolboxLauncher?.setOnClickListener { openAppLauncherSheet() }
        prefs.registerOnSharedPreferenceChangeListener(prefListener)

        buildShortcutsStrip()
        refresh()
    }

    fun applyTheme(dark: Boolean) {
        isDarkTheme = dark
        postUiSafe {
            applyCardStyles()
            buildShortcutsStrip()
            renderFavoritesStrip(latestFavoriteEntries)
            if (launcherDialog?.isShowing == true) {
                applyLauncherSheetTheme()
                renderLauncherList()
            }
        }
    }

    fun refresh() {
        if (!isUiAlive()) return
        applyCardStyles()
        buildShortcutsStrip()
        if (refreshQueued.getAndSet(true)) return

        runCatching {
            ioExecutor.execute {
                try {
                    if (isDetached) return@execute
                    val pm = activity.packageManager
                    val apps = queryLaunchableAppsOffMain(pm)
                    val prunedFavorites = pruneAndResolveFavoritesOffMain(pm, apps)
                    cachedInstalledCount = apps.size
                    latestFavoriteEntries = prunedFavorites
                    postUiSafe {
                        tvMoreToolboxLauncherBadge?.text = "${apps.size} apps ›"
                        renderFavoritesStrip(prunedFavorites)
                        if (launcherDialog?.isShowing == true) {
                            launcherApps = apps
                            renderLauncherList()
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
        runCatching { prefs.unregisterOnSharedPreferenceChangeListener(prefListener) }
        runCatching { launcherDialog?.dismiss() }
        launcherDialog = null
        activeDialogs.forEach { d -> runCatching { if (d.isShowing) d.dismiss() } }
        activeDialogs.clear()
        clearLauncherMemory()
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { ioExecutor.shutdownNow() }
        rowMoreToolboxLauncher = null
        tvMoreToolboxLauncherBadge = null
        tvMoreToolboxFavoritesEmpty = null
        scrollMoreToolboxFavorites = null
        layoutMoreToolboxFavoritesStrip = null
        layoutMoreToolboxShortcutsStrip = null
    }

    private fun clearLauncherMemory() {
        launcherIconCache.clear()
        pendingIconLoads.clear()
        launcherApps = emptyList()
        launcherSheetRoot = null
        launcherHandleBar = null
        launcherTitleView = null
        launcherSubtitleView = null
        launcherCloseBtn = null
        launcherSearchInput = null
        launcherListContainer = null
    }

    // -------------------------------------------------------------------------
    // MORE TAB CARD STRIPS (FAVORITES + 7 OEM-SAFE SHORTCUTS)
    // -------------------------------------------------------------------------

    private fun applyCardStyles() {
        tvMoreToolboxLauncherBadge?.apply {
            setTextColor(colorCyan)
            background = makeRoundDrawable(colorSurface, colorBorder, 99)
        }
        tvMoreToolboxFavoritesEmpty?.setTextColor(colorMuted)
    }

    private fun renderFavoritesStrip(favorites: List<AppEntry>) {
        val strip = layoutMoreToolboxFavoritesStrip ?: return
        val scroll = scrollMoreToolboxFavorites ?: return
        val emptyView = tvMoreToolboxFavoritesEmpty ?: return

        strip.removeAllViews()
        if (favorites.isEmpty()) {
            scroll.visibility = View.GONE
            emptyView.visibility = View.VISIBLE
            return
        }

        emptyView.visibility = View.GONE
        scroll.visibility = View.VISIBLE
        favorites.forEachIndexed { idx, entry ->
            val chip = TextView(activity).apply {
                text = "★ ${entry.label}"
                setTextColor(colorText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER_VERTICAL
                minHeight = dp(48)
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
                maxWidth = dp(170)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = makeRoundDrawable(colorSurface, colorCyanStroke, 12)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (idx < favorites.lastIndex) marginEnd = dp(8)
                }
                setOnClickListener { launchAppPackage(entry.packageName, entry.label) }
            }
            strip.addView(chip)
        }
    }

    private fun buildShortcutsStrip() {
        val strip = layoutMoreToolboxShortcutsStrip ?: return
        strip.removeAllViews()

        val shortcuts = listOf(
            ResolvedShortcut(
                label = "Storage",
                intents = listOf(
                    Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS),
                    Intent(Settings.ACTION_MANAGE_ALL_APPLICATIONS_SETTINGS),
                    Intent(Settings.ACTION_SETTINGS)
                )
            ),
            ResolvedShortcut(
                label = "All Apps",
                intents = listOf(
                    Intent(Settings.ACTION_MANAGE_ALL_APPLICATIONS_SETTINGS),
                    Intent(Settings.ACTION_APPLICATION_SETTINGS),
                    Intent(Settings.ACTION_SETTINGS)
                )
            ),
            ResolvedShortcut(
                label = "Sound",
                intents = listOf(
                    Intent(Settings.ACTION_SOUND_SETTINGS),
                    Intent(Settings.ACTION_SETTINGS)
                )
            ),
            ResolvedShortcut(
                label = "Display",
                intents = listOf(
                    Intent(Settings.ACTION_DISPLAY_SETTINGS),
                    Intent(Settings.ACTION_SETTINGS)
                )
            ),
            ResolvedShortcut(
                label = "Battery",
                intents = listOf(
                    Intent(Intent.ACTION_POWER_USAGE_SUMMARY),
                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                    Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS),
                    Intent(Settings.ACTION_SETTINGS)
                )
            ),
            ResolvedShortcut(
                label = "Accessibility",
                intents = listOf(
                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
                    Intent(Settings.ACTION_SETTINGS)
                )
            ),
            ResolvedShortcut(
                label = "Developer Options",
                intents = listOf(
                    Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                ),
                requiresDevEnabledCheck = true
            )
        )

        shortcuts.forEachIndexed { idx, shortcut ->
            val chip = TextView(activity).apply {
                text = "${shortcut.label} ↗"
                setTextColor(colorText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                minHeight = dp(48)
                setPadding(dp(14), dp(10), dp(14), dp(10))
                background = makeRoundDrawable(colorSurface, colorBorder, 12)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (idx < shortcuts.lastIndex) marginEnd = dp(8)
                }
                setOnClickListener { openSystemShortcut(shortcut) }
            }
            strip.addView(chip)
        }
    }

    private fun openSystemShortcut(shortcut: ResolvedShortcut) {
        if (shortcut.requiresDevEnabledCheck) {
            val devEnabled = runCatching {
                Settings.Global.getInt(
                    activity.contentResolver,
                    Settings.Global.DEVELOPMENT_SETTINGS_ENABLED,
                    0
                ) == 1
            }.getOrDefault(false)
            if (!devEnabled) {
                Toast.makeText(
                    activity,
                    "Developer options disabled — open Settings → About phone → tap Build number 7×.",
                    Toast.LENGTH_LONG
                ).show()
                return
            }
        }

        for (candidate in shortcut.intents) {
            try {
                val safeIntent = Intent(candidate).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                activity.startActivity(safeIntent)
                return
            } catch (_: ActivityNotFoundException) {
                // Try next OEM-safe fallback intent
            } catch (_: SecurityException) {
                // Try next OEM-safe fallback intent
            } catch (_: Exception) {
                // Try next OEM-safe fallback intent
            }
        }
        Toast.makeText(
            activity,
            "${shortcut.label} settings screen is unavailable on this device.",
            Toast.LENGTH_SHORT
        ).show()
    }

    // -------------------------------------------------------------------------
    // SEARCHABLE APP LAUNCHER BOTTOM SHEET (LAZY BOUNDED 40dp ICONS)
    // -------------------------------------------------------------------------

    fun openAppLauncherSheet() {
        if (!isUiAlive()) return
        val existing = launcherDialog
        if (existing != null && existing.isShowing) {
            refresh()
            return
        }

        launcherQuery = ""
        launcherIconCache.clear()
        pendingIconLoads.clear()

        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(true)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(16))
        }
        launcherSheetRoot = root

        val baseLeft = root.paddingLeft
        val baseTop = root.paddingTop
        val baseRight = root.paddingRight
        val baseBottom = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bottomInset = insets.getInsets(WindowInsetsCompat.Type.navigationBars() or WindowInsetsCompat.Type.ime()).bottom
            view.setPadding(baseLeft, baseTop, baseRight, baseBottom + bottomInset)
            insets
        }

        val handleBar = View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(12)
            }
        }
        root.addView(handleBar)
        launcherHandleBar = handleBar

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        }
        val titleView = TextView(activity).apply {
            text = "App Launcher"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val subtitleView = TextView(activity).apply {
            text = cachedInstalledCount?.let { "$it launchable apps · Tap ★ to pin" } ?: "Scanning launchable apps…"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
        }
        titleCol.addView(titleView)
        titleCol.addView(subtitleView)
        launcherTitleView = titleView
        launcherSubtitleView = subtitleView

        val closeBtn = TextView(activity).apply {
            text = "✕"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
            minWidth = dp(48)
            minHeight = dp(48)
            setOnClickListener { runCatching { dialog.dismiss() } }
        }
        launcherCloseBtn = closeBtn
        headerRow.addView(titleCol)
        headerRow.addView(closeBtn)
        root.addView(headerRow)

        val etSearch = EditText(activity).apply {
            hint = "Filter by app name or package…"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setSingleLine(true)
            minHeight = dp(48)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    launcherQuery = s?.toString()?.trim()?.lowercase(Locale.US).orEmpty()
                    renderLauncherList()
                }
            })
        }
        root.addView(etSearch)
        launcherSearchInput = etSearch

        val scroll = ScrollView(activity).apply {
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (activity.resources.displayMetrics.heightPixels * 0.68f).toInt()
            )
        }
        val listCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        launcherListContainer = listCol
        scroll.addView(listCol)
        root.addView(scroll)

        dialog.setContentView(root)
        activeDialogs.add(dialog)
        dialog.setOnDismissListener {
            activeDialogs.remove(dialog)
            if (launcherDialog === dialog) {
                launcherDialog = null
                clearLauncherMemory()
            }
        }
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        launcherDialog = dialog
        applyLauncherSheetTheme()

        listCol.addView(TextView(activity).apply {
            text = "Loading installed apps…"
            setTextColor(colorMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, dp(16), 0, dp(16))
        })

        runCatching { dialog.show() }.onFailure {
            activeDialogs.remove(dialog)
            clearLauncherMemory()
            return
        }

        ioExecutor.execute {
            if (isDetached) return@execute
            val pm = activity.packageManager
            val apps = queryLaunchableAppsOffMain(pm)
            val prunedFavs = pruneAndResolveFavoritesOffMain(pm, apps)
            cachedInstalledCount = apps.size
            latestFavoriteEntries = prunedFavs
            postUiSafe {
                if (launcherDialog?.isShowing == true) {
                    launcherApps = apps
                    tvMoreToolboxLauncherBadge?.text = "${apps.size} apps ›"
                    renderFavoritesStrip(prunedFavs)
                    renderLauncherList()
                }
            }
        }
    }

    private fun applyLauncherSheetTheme() {
        launcherSheetRoot?.background = makeTopRoundedDrawable(colorCard, colorBorder, 20)
        launcherHandleBar?.background = makeRoundDrawable(colorBorder, colorBorder, 4)
        launcherTitleView?.setTextColor(colorText)
        launcherSubtitleView?.setTextColor(colorMuted)
        launcherCloseBtn?.apply {
            setTextColor(colorMutedBright)
            background = makeRoundDrawable(colorSurface, colorBorder, 12)
        }
        launcherSearchInput?.apply {
            setTextColor(colorText)
            setHintTextColor(colorMuted)
            background = makeRoundDrawable(colorSurface, colorBorder, 12)
        }
    }

    private fun renderLauncherList() {
        val listCol = launcherListContainer ?: return
        listCol.removeAllViews()

        val favSet = readFavoritesList().toSet()
        val filtered = launcherApps
            .filter { entry ->
                launcherQuery.isEmpty() ||
                    entry.label.lowercase(Locale.US).contains(launcherQuery) ||
                    entry.packageName.lowercase(Locale.US).contains(launcherQuery)
            }
            .sortedWith(
                compareByDescending<AppEntry> { favSet.contains(it.packageName) }
                    .thenBy { it.label.lowercase(Locale.US) }
            )

        launcherSubtitleView?.text = "${filtered.size} shown (${launcherApps.size} total) · ★ pins to Toolbox"

        if (filtered.isEmpty()) {
            listCol.addView(TextView(activity).apply {
                text = if (launcherApps.isEmpty()) "No launchable apps found." else "No apps match '$launcherQuery'."
                setTextColor(colorMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(dp(8), dp(18), dp(8), dp(18))
            })
            return
        }

        val iconPx = dp(40)
        for (entry in filtered) {
            val isFav = favSet.contains(entry.packageName)
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(56)
                setPadding(dp(10), dp(8), dp(8), dp(8))
                background = makeRoundDrawable(
                    if (isFav) colorActiveCardBg else colorSurface,
                    if (isFav) colorCyanStroke else colorBorder,
                    12
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
            }

            // Clickable app launch zone (icon + label + package)
            val launchArea = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(48)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(6)
                }
                setOnClickListener { launchAppPackage(entry.packageName, entry.label) }
            }

            val iconView = ImageView(activity).apply {
                layoutParams = LinearLayout.LayoutParams(iconPx, iconPx).apply {
                    marginEnd = dp(10)
                }
                scaleType = ImageView.ScaleType.FIT_CENTER
                val cached = launcherIconCache[entry.packageName]
                if (cached != null) {
                    setImageDrawable(cached)
                } else {
                    setImageDrawable(makeRoundDrawable(colorCard, colorBorder, 10))
                    requestBoundedIconAsync(entry.packageName, iconPx, this)
                }
            }
            launchArea.addView(iconView)

            val labelCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            labelCol.addView(TextView(activity).apply {
                text = entry.label
                setTextColor(colorText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            labelCol.addView(TextView(activity).apply {
                text = entry.packageName
                setTextColor(colorMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                typeface = Typeface.MONOSPACE
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            launchArea.addView(labelCol)
            row.addView(launchArea)

            val starBtn = TextView(activity).apply {
                text = if (isFav) "★" else "☆"
                setTextColor(if (isFav) colorWarning else colorMutedBright)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                gravity = Gravity.CENTER
                minWidth = dp(48)
                minHeight = dp(48)
                background = makeRoundDrawable(colorCard, if (isFav) colorWarning else colorBorder, 10)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(6) }
                setOnClickListener { toggleFavoritePackage(entry.packageName) }
            }
            row.addView(starBtn)

            val infoBtn = TextView(activity).apply {
                text = "App info"
                setTextColor(colorCyan)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                minWidth = dp(48)
                minHeight = dp(48)
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = makeRoundDrawable(colorCard, colorBorder, 10)
                setOnClickListener { openAppDetailsSettings(entry.packageName, entry.label) }
            }
            row.addView(infoBtn)

            listCol.addView(row)
        }
    }

    private fun requestBoundedIconAsync(pkgName: String, maxPx: Int, targetView: ImageView) {
        targetView.tag = pkgName
        if (pendingIconLoads.contains(pkgName)) return
        pendingIconLoads.add(pkgName)
        runCatching {
            ioExecutor.execute {
                if (isDetached || launcherDialog?.isShowing != true) return@execute
                val scaled = loadBoundedAppIcon(activity.packageManager, pkgName, maxPx)
                postUiSafe {
                    pendingIconLoads.remove(pkgName)
                    if (launcherDialog?.isShowing != true) return@postUiSafe
                    if (scaled != null) {
                        launcherIconCache[pkgName] = scaled
                        if (targetView.tag == pkgName) {
                            targetView.setImageDrawable(scaled)
                        }
                    }
                }
            }
        }.onFailure {
            pendingIconLoads.remove(pkgName)
        }
    }

    private fun loadBoundedAppIcon(pm: PackageManager, pkgName: String, maxPx: Int): Drawable? {
        return runCatching {
            val raw = pm.getApplicationIcon(pkgName)
            val safeSize = maxPx.coerceIn(32, 160)
            val bmp = Bitmap.createBitmap(safeSize, safeSize, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            raw.setBounds(0, 0, safeSize, safeSize)
            raw.draw(canvas)
            BitmapDrawable(activity.resources, bmp)
        }.getOrNull()
    }

    private fun toggleFavoritePackage(pkgName: String) {
        val current = readFavoritesList().toMutableList()
        if (current.contains(pkgName)) {
            current.removeAll { it == pkgName }
        } else {
            if (current.size >= MAX_FAVORITE_PACKAGES) {
                Toast.makeText(activity, "Maximum $MAX_FAVORITE_PACKAGES favorites reached.", Toast.LENGTH_SHORT).show()
                return
            }
            current.add(0, pkgName)
        }
        saveFavoritesList(current)
        val mapByPkg = launcherApps.associateBy { it.packageName }
        val resolved = current.mapNotNull { pkg ->
            mapByPkg[pkg] ?: resolveSingleAppEntry(activity.packageManager, pkg)
        }
        latestFavoriteEntries = resolved
        renderFavoritesStrip(resolved)
        if (launcherDialog?.isShowing == true) {
            renderLauncherList()
        }
    }

    private fun launchAppPackage(pkgName: String, label: String) {
        try {
            val launchIntent = activity.packageManager.getLaunchIntentForPackage(pkgName)
            if (launchIntent == null) {
                Toast.makeText(activity, "No launchable activity for $label.", Toast.LENGTH_SHORT).show()
                return
            }
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            activity.startActivity(launchIntent)
        } catch (_: Exception) {
            Toast.makeText(activity, "Unable to launch $label.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openAppDetailsSettings(pkgName: String, label: String) {
        try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$pkgName")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(activity, "App info unavailable for $label.", Toast.LENGTH_SHORT).show()
        }
    }

    // -------------------------------------------------------------------------
    // PACKAGE DISCOVERY, DEDUPLICATION & SILENT PRUNING
    // -------------------------------------------------------------------------

    private fun queryLaunchableAppsOffMain(pm: PackageManager): List<AppEntry> {
        val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val infos = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(mainIntent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(mainIntent, 0)
            }
        }.getOrDefault(emptyList())

        val selfPkg = activity.packageName
        val deduped = linkedMapOf<String, AppEntry>()
        for (ri in infos) {
            val pkgName = ri.activityInfo?.packageName?.trim().orEmpty()
            if (pkgName.isEmpty() || pkgName == selfPkg) continue
            if (deduped.containsKey(pkgName)) continue
            val label = runCatching {
                ri.loadLabel(pm)?.toString()?.trim()
            }.getOrNull().orEmpty().ifEmpty { pkgName }
            deduped[pkgName] = AppEntry(packageName = pkgName, label = label)
        }
        return deduped.values.sortedBy { it.label.lowercase(Locale.US) }
    }

    private fun pruneAndResolveFavoritesOffMain(
        pm: PackageManager,
        installedApps: List<AppEntry>
    ): List<AppEntry> {
        val stored = readFavoritesList()
        if (stored.isEmpty()) return emptyList()

        val installedByPkg = installedApps.associateBy { it.packageName }
        val keptPackages = mutableListOf<String>()
        val resolved = mutableListOf<AppEntry>()
        var changed = false

        for (pkgName in stored) {
            val match = installedByPkg[pkgName]
            if (match != null) {
                keptPackages.add(pkgName)
                resolved.add(match)
            } else if (isPackageInstalled(pm, pkgName)) {
                val entry = resolveSingleAppEntry(pm, pkgName)
                if (entry != null) {
                    keptPackages.add(pkgName)
                    resolved.add(entry)
                } else {
                    changed = true
                }
            } else {
                changed = true
            }
        }
        if (changed) {
            saveFavoritesList(keptPackages)
        }
        return resolved
    }

    private fun isPackageInstalled(pm: PackageManager, pkgName: String): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(pkgName, PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(pkgName, 0)
            }
            true
        }.getOrDefault(false)
    }

    private fun resolveSingleAppEntry(pm: PackageManager, pkgName: String): AppEntry? {
        return runCatching {
            val appInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getApplicationInfo(pkgName, PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(pkgName, 0)
            }
            val label = pm.getApplicationLabel(appInfo).toString().trim().ifEmpty { pkgName }
            AppEntry(packageName = pkgName, label = label)
        }.getOrNull()
    }

    private fun readFavoritesList(): List<String> = parseFavoritesFromPrefs(prefs)

    private fun saveFavoritesList(list: List<String>) {
        val arr = JSONArray()
        list.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX_FAVORITE_PACKAGES)
            .forEach { arr.put(it) }
        prefs.edit().putString(KEY_TOOLBOX_FAVORITES_JSON, arr.toString()).apply()
    }

    // -------------------------------------------------------------------------
    // AMOLED / LIGHT MODE THEME TOKENS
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
    private val colorWarning: Int get() = 0xFFF59E0B.toInt()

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

    companion object {
        const val KEY_TOOLBOX_FAVORITES_JSON = "toolbox_favorite_packages_json"
        const val MAX_FAVORITE_PACKAGES = 50

        fun sanitizeFavoritePackageList(rawList: List<String>): List<String> =
            rawList.asSequence()
                .map { it.trim() }
                .filter { pkg ->
                    pkg.isNotEmpty() &&
                        pkg.length <= 200 &&
                        !pkg.contains(" ") &&
                        pkg.contains(".")
                }
                .distinct()
                .take(MAX_FAVORITE_PACKAGES)
                .toList()

        fun parseFavoritesFromPrefs(prefs: SharedPreferences): List<String> {
            val raw = prefs.getString(KEY_TOOLBOX_FAVORITES_JSON, "[]") ?: "[]"
            val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
            val out = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val item = arr.optString(i, "").trim()
                if (item.isNotEmpty()) out.add(item)
            }
            return sanitizeFavoritePackageList(out)
        }
    }
}
