package com.example.floatingvolume.sketch

import com.example.floatingvolume.AppLockManager
import com.example.floatingvolume.MemoryCoordinator
import com.example.floatingvolume.TrimMemoryCompat
import com.example.floatingvolume.BuildConfig
import com.example.floatingvolume.MainActivity
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.DocumentsContract
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import com.example.floatingvolume.FloatingVolumeService
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Ferrite Sketch Studio Activity:
 * - Zero XML inflation bloat, 0 MB standby RAM on close, duress-guarded, and zero added permissions.
 * - Features Context-Sensitive Tool Options Bar, Quick Layers/BG/Grid Popover, Radial Color Bubble Palette,
 *   Independent Top/Bottom Tool Strip & Multi-Row Palette Ribbon, Live Transform Action Bar,
 *   Brush Tip Studio, HSV Color Picker, Visual Gallery, 3x3 Resize Sheet, Speedpaint Scrubber,
 *   and real Ferrite Smart Screenshot -> Chat OCR workflow integration.
 */
class SketchMiniActivity : AppCompatActivity() {

    private val PREFS = "ferrite_sketch_prefs"
    private val REQ_IMPORT_IMAGE = 7101
    private val REQ_IMPORT_ZIP = 7102
    private val REQ_IMPORT_ORA = 7103
    private val REQ_IMPORT_FONT = 7104
    private val REQ_IMPORT_TIP = 7105
    private val REQ_IMPORT_SETTINGS = 7106
    private val REQ_IMPORT_REF = 7107
    private val REQ_PICK_SAF_MIRROR_TREE = 7108
    private val REQ_EXPORT_ZIP = 7201
    private val REQ_EXPORT_BATCH_ZIP = 7202
    private val REQ_EXPORT_ORA = 7203
    private val REQ_EXPORT_PDF = 7204
    private val REQ_EXPORT_TIP = 7205
    private val REQ_EXPORT_SETTINGS = 7206
    private val REQ_EXPORT_SAF_RASTER = 7207

    private lateinit var memoryManager: SketchMemoryManager
    private lateinit var engine: SketchEngine
    private lateinit var canvasView: SketchCanvasView
    private lateinit var rootFrame: FrameLayout
    private lateinit var mainColumn: LinearLayout
    private lateinit var topBar: LinearLayout
    private lateinit var statusTv: TextView
    private lateinit var toolOptionsScroll: HorizontalScrollView
    private lateinit var toolOptionsRow: LinearLayout
    private lateinit var paletteRibbon: LinearLayout
    private lateinit var toolbarScroll: HorizontalScrollView
    private lateinit var toolbarRow: LinearLayout
    private lateinit var canvasHost: FrameLayout
    private lateinit var floatingToolPanel: LinearLayout
    private lateinit var floatingColorPanel: LinearLayout
    private lateinit var quickLayersPopover: LinearLayout
    private lateinit var transformActionBar: LinearLayout
    private lateinit var zoomBadgeBtn: Button
    private lateinit var layersQuickBtn: ImageButton
    private lateinit var paletteFab: Button
    private lateinit var offsetDrawBtn: Button
    private lateinit var polyActionsRow: LinearLayout
    private val radialBubbles = mutableListOf<View>()
    private var radialExpanded = false

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ferrite-sketch-io").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeProjectId: String? = null
    private var activeProjectName: String = "Untitled Sketch"
    private var isDarkTheme = true
    private var duressDecoy = false
    private val settings = SketchSettingsSheet.SettingsState()

    private var lastColorSwatches = mutableListOf(
        Color.parseColor("#FFFFFF"), Color.parseColor("#0F172A"), Color.parseColor("#EF4444"),
        Color.parseColor("#F59E0B"), Color.parseColor("#22C55E"), Color.parseColor("#06B6D4"),
        Color.parseColor("#38BDF8"), Color.parseColor("#3B82F6"), Color.parseColor("#A855F7"),
        Color.parseColor("#EC4899"), Color.parseColor("#94A3B8"), Color.TRANSPARENT
    )
    private val customPaletteSwatches = mutableListOf<Int>()
    private val favoriteTipIds = mutableSetOf<String>()
    private val toolbarConfigs = mutableListOf<SketchStudioSheets.ToolbarItemConfig>()

    private var volUpDown = false
    private var volDownDown = false
    private var pendingHoldUndoRunnable: Runnable? = null
    private var pendingHoldRedoRunnable: Runnable? = null
    private var exportSpeedpaintCancel = AtomicBoolean(false)
    private var pendingSafExport: SafExportRequest? = null
    private var pendingZipIncludeHistory: Boolean = true
    private val activeDialogs = mutableListOf<Dialog>()

    private data class SafExportRequest(
        val asJpeg: Boolean,
        val transparentPng: Boolean,
        val jpegQuality: Int,
        val pixelScale: Int,
        val cropToSelection: Boolean
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

        isDarkTheme = true // Dark-only cyber-glass chrome; canvas paper stays independent
        duressDecoy = runCatching { AppLockManager.isDuressSessionActive() }.getOrDefault(false)
        loadSketchPrefs()
        initToolbarConfigs()

        val dm = resources.displayMetrics
        val (initW, initH) = when (settings.newCanvasPreset) {
            "AUTO" -> Pair(dm.widthPixels.coerceIn(512, 2048), dm.heightPixels.coerceIn(512, 2048))
            "AUTO_REDUCED" -> Pair((dm.widthPixels * 0.75f).toInt().coerceIn(480, 1600), (dm.heightPixels * 0.75f).toInt().coerceIn(480, 1600))
            else -> Pair(1080, 1080)
        }

        memoryManager = SketchMemoryManager(this)
        MemoryCoordinator.registerParticipant("sketch_mini") {
            mainHandler.post { runCatching { memoryManager.releaseCaches() } }
        }
        engine = SketchEngine(cacheDir, memoryManager, initW, initH).apply {
            backgroundExecutor = worker
            onLayerLockedWarning = {
                mainHandler.post { Toast.makeText(this@SketchMiniActivity, "Active layer is locked", Toast.LENGTH_SHORT).show() }
            }
        }
        canvasView = SketchCanvasView(this, engine).apply {
            isDarkTheme = this@SketchMiniActivity.isDarkTheme
            setHardwareAccelerationEnabled(settings.hwAccelEnabled)
        }

        applyAppLockWindowSecurity()
        buildUi()
        wireCanvasCallbacks()
        syncSettingsToRuntime()
        applyTheme()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (radialExpanded) {
                    toggleRadialPalette(false)
                    return
                }
                if (quickLayersPopover.visibility == View.VISIBLE) {
                    quickLayersPopover.visibility = View.GONE
                    return
                }
                if (settings.backKeyUndo && engine.undoStore.canUndo()) {
                    performUndo()
                    return
                }
                markReturnToken()
                finish()
            }
        })

        // Handle Ferrite Smart Screenshot annotation handoff (strictly disabled during duress session)
        val incomingUri = if (!duressDecoy) {
            intent?.getStringExtra(EXTRA_SOURCE_URI)?.let { runCatching { Uri.parse(it) }.getOrNull() } ?: intent?.data
        } else null

        if (incomingUri != null) {
            worker.execute {
                val bmp = engine.decodeSampledBitmapFromUri(this, incomingUri, 2048)
                mainHandler.post {
                    if (bmp != null) {
                        engine.pendingImage = SketchEngine.PendingImageOverlay(
                            bitmap = bmp,
                            centerX = engine.canvasWidth / 2f,
                            centerY = engine.canvasHeight / 2f,
                            scale = minOf(engine.canvasWidth.toFloat() / bmp.width, engine.canvasHeight.toFloat() / bmp.height).coerceAtMost(1f)
                        )
                        updateTransformActionBar()
                        canvasView.invalidate()
                        statusTv.text = "Loaded image (position or Apply ✓)"
                    } else {
                        statusTv.text = "Could not open image"
                    }
                }
            }
        } else if (!duressDecoy && settings.autoOpenLast) {
            val latest = SketchStorage.listProjects(this, includeAutosaves = true).firstOrNull()
            if (latest != null) {
                worker.execute {
                    val loaded = SketchStorage.loadProject(this, latest.id, 1, latest.isAutosave)
                    if (loaded != null) {
                        mainHandler.post {
                            engine.loadProjectBundle(loaded.first, loaded.second)
                            activeProjectId = latest.id
                            activeProjectName = latest.name
                            canvasView.resetView(false)
                            updateStatus()
                        }
                    }
                }
            }
        }
    }

    private fun initToolbarConfigs() {
        if (toolbarConfigs.isNotEmpty()) return
        val defaults = listOf(
            "brush" to "Brush",
            "recolor" to "Recolor",
            "eraser" to "Eraser",
            "offset_brush" to "Offset Brush",
            "eyedropper" to "Eyedropper",
            "pan" to "Pan / Zoom",
            "fill" to "Flood Fill",
            "lasso_fill" to "Lasso Fill",
            "line" to "Line",
            "bezier" to "Bezier Curve",
            "arrow" to "Arrow",
            "shape" to "Shapes",
            "selection" to "Selection",
            "text" to "Text",
            "image" to "Insert Image",
            "blur" to "Blur",
            "liquify" to "Liquify",
            "mosaic" to "Mosaic",
            "layers" to "Layers",
            "tips" to "Brush Studio",
            "symmetry" to "Symmetry",
            "grid" to "Grid / Mode",
            "resize" to "Resize Canvas",
            "saves" to "Gallery / Saves",
            "export" to "Export",
            "speedpaint" to "Timelapse",
            "clear" to "Clear Layer"
        )
        defaults.forEach { (id, lbl) ->
            toolbarConfigs.add(SketchStudioSheets.ToolbarItemConfig(id, lbl, visible = true, pinned = true))
        }
    }

    private fun buildUi() {
        rootFrame = FrameLayout(this)
        mainColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Top Bar (48dp touch targets)
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(4), dp(6), dp(4))
        }
        val backBtn = makeIconBtn(SketchIcons.Kind.CLOSE, "Close Sketch") {
            markReturnToken()
            finish()
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(dp(6), 0, dp(4), 0)
        }
        val titleTv = TextView(this).apply {
            text = "FERRITE SKETCH"
            textSize = 13f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            maxLines = 1
        }
        statusTv = TextView(this).apply {
            text = "${engine.canvasWidth}x${engine.canvasHeight} · 100%"
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            maxLines = 1
        }
        titleCol.addView(titleTv)
        titleCol.addView(statusTv)

        val undoBtn = makeIconBtn(SketchIcons.Kind.UNDO, "Undo (hold for repeat)") { performUndo() }
        attachHoldRepeat(undoBtn, true)
        val redoBtn = makeIconBtn(SketchIcons.Kind.REDO, "Redo (hold for repeat)") { performRedo() }
        attachHoldRepeat(redoBtn, false)
        val ramBtn = makeIconBtn(SketchIcons.Kind.MEMORY, "RAM breakdown") { showRamModal() }
        val bannerBtn = makeIconBtn(SketchIcons.Kind.BANNER, "Read-only Banner mode") { toggleBannerMode() }
        val settingsBtn = makeIconBtn(SketchIcons.Kind.SETTINGS, "Sketch Settings") { openSettingsSheet() }

        topBar.addView(backBtn)
        topBar.addView(titleCol)
        topBar.addView(undoBtn)
        topBar.addView(redoBtn)
        topBar.addView(ramBtn)
        topBar.addView(bannerBtn)
        topBar.addView(settingsBtn)

        // Context-Sensitive Tool Options Bar
        toolOptionsScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        toolOptionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(3), dp(6), dp(3))
        }
        toolOptionsScroll.addView(toolOptionsRow)

        // Customizable Multi-Row Palette Ribbon
        paletteRibbon = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(2), dp(6), dp(2))
        }
        rebuildPaletteRibbon()

        // Canvas Host + Overlays
        canvasHost = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        canvasHost.addView(canvasView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Top-Left Zoom % Badge (tap to reset 1:1, long-press Fit)
        zoomBadgeBtn = Button(this).apply {
            text = "100%"
            isAllCaps = false
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setPadding(dp(8), dp(2), dp(8), dp(2))
            setOnClickListener { canvasView.resetView(oneToOne = true); updateStatus() }
            setOnLongClickListener { canvasView.resetView(oneToOne = false); updateStatus(); true }
        }
        canvasHost.addView(zoomBadgeBtn, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)).apply {
            gravity = Gravity.TOP or Gravity.START
            setMargins(dp(10), dp(10), 0, 0)
        })

        // Top-Right Floating Quick Layers Button
        layersQuickBtn = makeIconBtn(SketchIcons.Kind.LAYERS, "Quick Layers & Grid Popover") {
            toggleQuickLayersPopover()
        }
        canvasHost.addView(layersQuickBtn, FrameLayout.LayoutParams(dp(44), dp(44)).apply {
            gravity = Gravity.TOP or Gravity.END
            setMargins(0, dp(8), dp(10), 0)
        })

        // Quick On-Canvas Layers + Background + Grid Popover
        quickLayersPopover = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        canvasHost.addView(quickLayersPopover, FrameLayout.LayoutParams(dp(278), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.END
            setMargins(0, dp(58), dp(10), 0)
        })

        // Bottom-Left Radial Palette FAB
        paletteFab = Button(this).apply {
            text = ""
            setOnClickListener { toggleRadialPalette(!radialExpanded) }
            setOnLongClickListener { toggleRadialPalette(false); openFullColorPicker(); true }
        }
        canvasHost.addView(paletteFab, FrameLayout.LayoutParams(dp(46), dp(46)).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            setMargins(dp(12), 0, 0, dp(12))
        })

        // Floating Transform Action Bar (for Selection / Text / Image)
        transformActionBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        canvasHost.addView(transformActionBar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            setMargins(0, 0, 0, dp(12))
        })

        // Floating Offset-Cursor Hold trigger
        offsetDrawBtn = Button(this).apply {
            text = "HOLD TO DRAW"
            textSize = 11f
            typeface = Typeface.MONOSPACE
            visibility = View.GONE
            setOnTouchListener { _, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        canvasView.offsetCursorDrawing = true
                        canvasView.commitOffsetBrushPoint(true)
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        canvasView.offsetCursorDrawing = false
                        engine.endStroke("Offset Brush")
                        canvasView.invalidate()
                        true
                    }
                    else -> false
                }
            }
        }
        canvasHost.addView(offsetDrawBtn, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply {
            gravity = Gravity.BOTTOM or Gravity.END
            setMargins(0, 0, dp(12), dp(12))
        })

        // Polygonal Lasso action strip
        polyActionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
            setPadding(dp(6), dp(4), dp(6), dp(4))
        }
        polyActionsRow.addView(makeSmallPillBtn("Undo Pt") {
            if (engine.polyLassoPoints.isNotEmpty()) engine.polyLassoPoints.removeAt(engine.polyLassoPoints.lastIndex)
            canvasView.invalidate()
        })
        polyActionsRow.addView(makeSmallPillBtn("Reset") {
            engine.polyLassoPoints.clear(); canvasView.invalidate()
        })
        polyActionsRow.addView(makeSmallPillBtn("Capture") {
            if (engine.polyLassoPoints.size >= 3) {
                val p = android.graphics.Path().apply {
                    moveTo(engine.polyLassoPoints.first().first, engine.polyLassoPoints.first().second)
                    engine.polyLassoPoints.drop(1).forEach { lineTo(it.first, it.second) }
                    close()
                }
                val b = android.graphics.RectF()
                @Suppress("DEPRECATION")
                p.computeBounds(b, true)
                engine.captureSelection(b, p)
                engine.polyLassoPoints.clear()
                polyActionsRow.visibility = View.GONE
                updateTransformActionBar()
                canvasView.invalidate()
            }
        })
        canvasHost.addView(polyActionsRow, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            setMargins(0, dp(8), 0, 0)
        })

        // Customizable Tool Strip
        toolbarScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        toolbarRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(4), dp(6), dp(6))
        }
        toolbarScroll.addView(toolbarRow)

        rebuildToolOptionsBar()
        rebuildToolbar()
        reparentBars()

        rootFrame.addView(mainColumn, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Floating movable quick tool & color selector panels
        floatingToolPanel = buildFloatingQuickPanel("TOOLS", isToolPanel = true)
        floatingColorPanel = buildFloatingQuickPanel("COLOR", isToolPanel = false)
        floatingToolPanel.visibility = if (settings.showFloatingToolSelector) View.VISIBLE else View.GONE
        floatingColorPanel.visibility = if (settings.showFloatingColorSelector) View.VISIBLE else View.GONE
        rootFrame.addView(floatingToolPanel, FrameLayout.LayoutParams(dp(186), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.START
            setMargins(dp(10), dp(104), 0, 0)
        })
        rootFrame.addView(floatingColorPanel, FrameLayout.LayoutParams(dp(210), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.END
            setMargins(0, dp(104), dp(10), 0)
        })

        setContentView(rootFrame)
    }

    private fun reparentBars() {
        mainColumn.removeAllViews()
        mainColumn.addView(topBar)
        if (settings.placeToolStripAtTop) {
            mainColumn.addView(toolbarScroll)
            mainColumn.addView(toolOptionsScroll)
        } else {
            mainColumn.addView(toolOptionsScroll)
        }
        if (settings.paletteAtTop) mainColumn.addView(paletteRibbon)
        mainColumn.addView(canvasHost)
        if (!settings.paletteAtTop) mainColumn.addView(paletteRibbon)
        if (!settings.placeToolStripAtTop) mainColumn.addView(toolbarScroll)

        toolbarScroll.visibility = if (settings.showToolStrip && !canvasView.readOnlyBannerMode) View.VISIBLE else View.GONE
        paletteRibbon.visibility = if (settings.showPaletteRibbon && !canvasView.readOnlyBannerMode) View.VISIBLE else View.GONE
        layersQuickBtn.visibility = if (settings.showLayersBtn && !canvasView.readOnlyBannerMode) View.VISIBLE else View.GONE
    }

    private fun toggleRadialPalette(expand: Boolean) {
        radialBubbles.forEach { canvasHost.removeView(it) }
        radialBubbles.clear()
        radialExpanded = expand
        if (!expand) return

        val choices = lastColorSwatches.take(6) + listOf(Color.TRANSPARENT)
        val radius = dp(82).toFloat()
        val count = choices.size
        choices.forEachIndexed { idx, col ->
            val angleDeg = 90.0 * (idx.toDouble() / (count - 1).coerceAtLeast(1).toDouble())
            val rad = Math.toRadians(angleDeg)
            val dx = (cos(rad) * radius).roundToInt()
            val dy = (sin(rad) * radius).roundToInt()
            val bubble = View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(if (Color.alpha(col) == 0) Color.parseColor("#1E293B") else col)
                    setStroke(dp(2), if (col == engine.activeColor) Color.parseColor("#06B6D4") else Color.WHITE)
                }
                setOnClickListener {
                    engine.activeColor = col
                    if (!lastColorSwatches.contains(col)) lastColorSwatches.add(0, col)
                    hapticTick()
                    toggleRadialPalette(false)
                    rebuildPaletteRibbon()
                    updatePaletteFab()
                    updateStatus()
                }
                setOnLongClickListener {
                    engine.backgroundColor = col
                    engine.backgroundOpacity = if (Color.alpha(col) == 0) 0 else 255
                    canvasView.invalidate()
                    toggleRadialPalette(false)
                    true
                }
            }
            val lp = FrameLayout.LayoutParams(dp(34), dp(34)).apply {
                gravity = Gravity.BOTTOM or Gravity.START
                setMargins(dp(18) + dx, 0, 0, dp(18) + dy)
            }
            bubble.alpha = 0f; bubble.scaleX = 0.4f; bubble.scaleY = 0.4f
            canvasHost.addView(bubble, lp)
            radialBubbles.add(bubble)
            bubble.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(150L).start()
        }
    }

    private fun toggleQuickLayersPopover() {
        if (quickLayersPopover.visibility == View.VISIBLE) {
            quickLayersPopover.visibility = View.GONE
            return
        }
        rebuildQuickLayersPopover()
        quickLayersPopover.visibility = View.VISIBLE
    }

    private fun rebuildQuickLayersPopover() {
        quickLayersPopover.removeAllViews()
        val fg = Color.parseColor(if (isDarkTheme) "#F8FAFC" else "#0F172A")
        val muted = Color.parseColor(if (isDarkTheme) "#94A3B8" else "#475569")
        val layer = engine.activeLayer

        val hdr = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val thumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            engine.renderLayerThumbnail(engine.activeLayerIndex, 72)?.let { setImageBitmap(it) }
        }
        hdr.addView(thumb, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(8) })
        hdr.addView(TextView(this).apply {
            text = "${layer.name} (${engine.layers.size}/16)"
            textSize = 12.5f; typeface = Typeface.DEFAULT_BOLD; setTextColor(fg)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        hdr.addView(makeSmallPillBtn(if (layer.visible) "Eye ON" else "Eye OFF") {
            engine.toggleLayerVisibility(engine.activeLayerIndex); canvasView.invalidate(); rebuildQuickLayersPopover()
        })
        quickLayersPopover.addView(hdr)

        quickLayersPopover.addView(makeSectionLabel("Layer Opacity: ${layer.opacity * 100 / 255}%"))
        quickLayersPopover.addView(SeekBar(this).apply {
            max = 255; progress = layer.opacity
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, f: Boolean) {
                    if (f) { engine.setLayerOpacity(engine.activeLayerIndex, p); canvasView.invalidate() }
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        })

        val layerBtns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        layerBtns.addView(makeSmallPillBtn("+ Add Layer") {
            engine.addLayer(); canvasView.invalidate(); rebuildQuickLayersPopover()
        })
        layerBtns.addView(makeSmallPillBtn("Palette") { quickLayersPopover.visibility = View.GONE; openFullColorPicker() })
        layerBtns.addView(makeSmallPillBtn("All Layers ->") { quickLayersPopover.visibility = View.GONE; showLayersSheet() })
        quickLayersPopover.addView(layerBtns)

        quickLayersPopover.addView(makeSectionLabel("BG Opacity: ${engine.backgroundOpacity * 100 / 255}%"))
        quickLayersPopover.addView(SeekBar(this).apply {
            max = 255; progress = engine.backgroundOpacity
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, f: Boolean) {
                    if (f) { engine.backgroundOpacity = p; canvasView.invalidate() }
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        })

        quickLayersPopover.addView(makeSectionLabel("Grid Mode"))
        val gridRow = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val gridInner = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        SketchEngine.GridMode.values().forEach { gm ->
            gridInner.addView(makeSmallPillBtn(gm.name.take(4)) {
                engine.gridMode = gm; canvasView.invalidate()
            })
        }
        gridRow.addView(gridInner)
        quickLayersPopover.addView(gridRow)
    }

    private fun updateTransformActionBar() {
        transformActionBar.removeAllViews()
        val hasSel = engine.selection != null
        val hasImg = engine.pendingImage != null
        val hasTxt = engine.pendingText != null
        if (!hasSel && !hasImg && !hasTxt) {
            transformActionBar.visibility = View.GONE
            return
        }
        transformActionBar.visibility = View.VISIBLE
        if (hasSel) {
            transformActionBar.addView(makeSmallPillBtn("FlipH") { engine.flipSelection(true); canvasView.invalidate() })
            transformActionBar.addView(makeSmallPillBtn("FlipV") { engine.flipSelection(false); canvasView.invalidate() })
            transformActionBar.addView(makeSmallPillBtn("90°") { engine.selection?.let { it.rotationDeg += 90f }; canvasView.invalidate() })
            transformActionBar.addView(makeSmallPillBtn("Dup") { engine.copySelectionInPlace(); canvasView.invalidate() })
            transformActionBar.addView(makeSmallPillBtn("RmBG") { engine.removeSelectionBackground(); canvasView.invalidate() })
        }
        if (hasImg) {
            transformActionBar.addView(makeSmallPillBtn("Round") {
                engine.pendingImage?.let { it.roundedCorners = !it.roundedCorners }
                Toast.makeText(this, "Rounded clip on apply: ${engine.pendingImage?.roundedCorners}", Toast.LENGTH_SHORT).show()
            })
            transformActionBar.addView(makeSmallPillBtn("90°") { engine.pendingImage?.let { it.rotationDeg += 90f }; canvasView.invalidate() })
        }
        if (hasTxt) {
            transformActionBar.addView(makeSmallPillBtn("Edit") {
                val pt = engine.pendingText ?: return@makeSmallPillBtn
                showTextInsertSheet(pt.centerX, pt.centerY)
            })
            transformActionBar.addView(makeSmallPillBtn("90°") { engine.pendingText?.let { it.rotationDeg += 90f }; canvasView.invalidate() })
        }
        transformActionBar.addView(makeSmallPillBtn("✕ Cancel") {
            engine.discardSelection(); engine.discardPendingImage(); engine.discardPendingText()
            updateTransformActionBar(); canvasView.invalidate()
        })
        transformActionBar.addView(makeSmallPillBtn("✓ Apply") {
            when {
                hasSel -> engine.commitSelection()
                hasImg -> engine.commitPendingImage()
                hasTxt -> engine.commitPendingText()
            }
            updateTransformActionBar(); canvasView.invalidate(); updateStatus()
        })
    }

    private fun rebuildToolOptionsBar() {
        toolOptionsRow.removeAllViews()
        when (engine.activeTool) {
            SketchEngine.Tool.BRUSH, SketchEngine.Tool.RECOLOR, SketchEngine.Tool.ERASER, SketchEngine.Tool.OFFSET_BRUSH -> {
                val sizeLabel = TextView(this).apply { text = "Size ${engine.brushSizePx.toInt()}"; textSize = 10.5f; typeface = Typeface.MONOSPACE; setTextColor(Color.parseColor("#94A3B8")) }
                val sizeSeek = SeekBar(this).apply {
                    max = 120; progress = engine.brushSizePx.toInt().coerceIn(1, 120)
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(s: SeekBar?, p: Int, f: Boolean) {
                            if (f) { engine.brushSizePx = p.coerceAtLeast(1).toFloat(); sizeLabel.text = "Size ${p.coerceAtLeast(1)}"; canvasView.invalidate() }
                        }
                        override fun onStartTrackingTouch(s: SeekBar?) {}
                        override fun onStopTrackingTouch(s: SeekBar?) {}
                    })
                }
                toolOptionsRow.addView(sizeLabel)
                toolOptionsRow.addView(sizeSeek, LinearLayout.LayoutParams(dp(96), ViewGroup.LayoutParams.WRAP_CONTENT))
                toolOptionsRow.addView(makeSmallPillBtn("Op:${engine.brushOpacityPct}%") {
                    engine.brushOpacityPct = when (engine.brushOpacityPct) { 100 -> 75; 75 -> 50; 50 -> 25; else -> 100 }
                    rebuildToolOptionsBar()
                })
                toolOptionsRow.addView(makeSmallPillBtn("Tip:${engine.activeTip.name.take(8)}") { showBrushStudioSheet() })
                toolOptionsRow.addView(makeSmallPillBtn("Sym:${engine.symmetryMode.name.take(6)}") {
                    val modes = SketchBrushEngine.SymmetryMode.values()
                    engine.symmetryMode = modes[(engine.symmetryMode.ordinal + 1) % modes.size]
                    rebuildToolOptionsBar(); canvasView.invalidate()
                })
            }
            SketchEngine.Tool.FILL, SketchEngine.Tool.LASSO_FILL -> {
                toolOptionsRow.addView(makeSmallPillBtn("Tol:${engine.fillTolerance}") {
                    engine.fillTolerance = when (engine.fillTolerance) { 12 -> 32; 32 -> 64; 64 -> 96; else -> 12 }
                    rebuildToolOptionsBar()
                })
                toolOptionsRow.addView(makeSmallPillBtn(if (engine.fillAllLayersOutline) "Outline: All" else "Outline: Layer") {
                    engine.fillAllLayersOutline = !engine.fillAllLayersOutline
                    rebuildToolOptionsBar()
                })
                toolOptionsRow.addView(makeSmallPillBtn(if (engine.activeTool == SketchEngine.Tool.FILL) "Mode: Bucket" else "Mode: Lasso") {
                    selectTool(if (engine.activeTool == SketchEngine.Tool.FILL) SketchEngine.Tool.LASSO_FILL else SketchEngine.Tool.FILL)
                })
            }
            SketchEngine.Tool.LINE -> {
                SketchEngine.LineStyle.values().forEach { ls ->
                    toolOptionsRow.addView(makeSmallPillBtn((if (engine.lineStyle == ls) "✓ " else "") + ls.name) {
                        engine.lineStyle = ls; rebuildToolOptionsBar()
                    })
                }
                toolOptionsRow.addView(makeSmallPillBtn("Persp:${engine.perspectiveMode.name.take(3)}") {
                    val pm = SketchBrushEngine.PerspectiveMode.values()
                    engine.perspectiveMode = pm[(engine.perspectiveMode.ordinal + 1) % pm.size]
                    canvasView.invalidate(); rebuildToolOptionsBar()
                })
                if (engine.perspectiveMode != SketchBrushEngine.PerspectiveMode.OFF) {
                    toolOptionsRow.addView(makeSmallPillBtn(if (engine.perspectiveSnapEnabled) "Snap: ON" else "Snap: OFF") {
                        engine.perspectiveSnapEnabled = !engine.perspectiveSnapEnabled; rebuildToolOptionsBar()
                    })
                }
            }
            SketchEngine.Tool.BEZIER -> {
                toolOptionsRow.addView(makeSmallPillBtn("Apply Curve") { canvasView.commitPendingBezier() })
                toolOptionsRow.addView(makeSmallPillBtn("Clear Points") { canvasView.clearPendingBezier() })
                toolOptionsRow.addView(makeSmallPillBtn("Size:${engine.brushSizePx.toInt()}") {
                    engine.brushSizePx = if (engine.brushSizePx >= 48f) 6f else engine.brushSizePx + 8f
                    rebuildToolOptionsBar()
                })
            }
            SketchEngine.Tool.GRADIENT -> {
                SketchGradientTool.Mode.values().forEach { m ->
                    toolOptionsRow.addView(makeSmallPillBtn(m.label) {
                        statusTv.text = "Gradient: ${m.label}"
                    })
                }
            }
            SketchEngine.Tool.SMUDGE -> {
                toolOptionsRow.addView(makeSmallPillBtn("Wet Blend · Size:${engine.brushSizePx.toInt()}") {
                    engine.brushSizePx = if (engine.brushSizePx >= 64f) 10f else engine.brushSizePx + 10f
                    rebuildToolOptionsBar()
                })
            }
            SketchEngine.Tool.CLONE -> {
                toolOptionsRow.addView(makeSmallPillBtn("Clone Stamp · Long-press source") {
                    statusTv.text = "Clone Stamp ready"
                })
            }
            SketchEngine.Tool.MAGIC_WAND -> {
                toolOptionsRow.addView(makeSmallPillBtn("Flood Tol: ${engine.fillTolerance}") {
                    engine.fillTolerance = if (engine.fillTolerance >= 90) 15 else engine.fillTolerance + 15
                    rebuildToolOptionsBar()
                })
            }
            SketchEngine.Tool.ARROW -> {
                SketchEngine.ArrowStyle.values().forEach { ast ->
                    toolOptionsRow.addView(makeSmallPillBtn((if (engine.arrowStyle == ast) "✓ " else "") + ast.name) {
                        engine.arrowStyle = ast; rebuildToolOptionsBar()
                    })
                }
                toolOptionsRow.addView(makeSmallPillBtn(if (engine.arrowReverse) "Rev: ON" else "Rev: OFF") {
                    engine.arrowReverse = !engine.arrowReverse; rebuildToolOptionsBar()
                })
            }
            SketchEngine.Tool.SHAPE -> {
                // Independent Shape Kind & Independent Fill/Stroke toggle (P1 fix!)
                SketchEngine.ShapeKind.values().forEach { sk ->
                    toolOptionsRow.addView(makeSmallPillBtn((if (engine.shapeKind == sk) "✓ " else "") + sk.name) {
                        engine.shapeKind = sk; rebuildToolOptionsBar()
                    })
                }
                toolOptionsRow.addView(makeSmallPillBtn(if (engine.shapeFilled) "Style: Filled" else "Style: Stroke") {
                    engine.shapeFilled = !engine.shapeFilled; rebuildToolOptionsBar()
                })
                toolOptionsRow.addView(makeSmallPillBtn("Comic 2p") { engine.applyComicGridTemplate(2); canvasView.invalidate() })
                toolOptionsRow.addView(makeSmallPillBtn("Comic 3p") { engine.applyComicGridTemplate(3); canvasView.invalidate() })
                toolOptionsRow.addView(makeSmallPillBtn("Comic 4p") { engine.applyComicGridTemplate(4); canvasView.invalidate() })
                toolOptionsRow.addView(makeSmallPillBtn("Comic 6p") { engine.applyComicGridTemplate(6); canvasView.invalidate() })
            }
            SketchEngine.Tool.SELECTION -> {
                SketchEngine.SelectionMode.values().forEach { sm ->
                    toolOptionsRow.addView(makeSmallPillBtn((if (engine.selectionMode == sm) "✓ " else "") + sm.name) {
                        engine.selectionMode = sm
                        polyActionsRow.visibility = if (sm == SketchEngine.SelectionMode.POLY_LASSO) View.VISIBLE else View.GONE
                        rebuildToolOptionsBar()
                    })
                }
            }
            SketchEngine.Tool.BLUR, SketchEngine.Tool.LIQUIFY, SketchEngine.Tool.MOSAIC -> {
                toolOptionsRow.addView(makeSmallPillBtn("Size:${engine.brushSizePx.toInt()}") {
                    engine.brushSizePx = if (engine.brushSizePx >= 48f) 14f else engine.brushSizePx + 14f
                    rebuildToolOptionsBar()
                })
                toolOptionsRow.addView(makeSmallPillBtn("Str:${(engine.effectStrength * 100).toInt()}%") {
                    engine.effectStrength = if (engine.effectStrength >= 0.9f) 0.25f else engine.effectStrength + 0.25f
                    rebuildToolOptionsBar()
                })
                if (engine.activeTool == SketchEngine.Tool.MOSAIC) {
                    toolOptionsRow.addView(makeSmallPillBtn("Blk:${engine.mosaicBlockPx}px") {
                        engine.mosaicBlockPx = when (engine.mosaicBlockPx) { 8 -> 14; 14 -> 24; 24 -> 36; else -> 8 }
                        rebuildToolOptionsBar()
                    })
                }
            }
            SketchEngine.Tool.TEXT -> {
                toolOptionsRow.addView(makeSmallPillBtn("Place / Edit Text") {
                    showTextInsertSheet(engine.canvasWidth / 2f, engine.canvasHeight / 2f)
                })
                toolOptionsRow.addView(makeSmallPillBtn("Size:${engine.textSizePx.toInt()}") {
                    engine.textSizePx = if (engine.textSizePx >= 128f) 36f else engine.textSizePx + 24f
                    canvasView.invalidate(); rebuildToolOptionsBar()
                })
                toolOptionsRow.addView(makeSmallPillBtn(if (engine.textOutline) "Outline: ON" else "Outline: OFF") {
                    engine.textOutline = !engine.textOutline; canvasView.invalidate(); rebuildToolOptionsBar()
                })
                toolOptionsRow.addView(makeSmallPillBtn("Import Font") { pickFile(REQ_IMPORT_FONT, "*/*") })
            }
            else -> {
                toolOptionsRow.addView(makeSmallPillBtn("Center View") { canvasView.resetView(false); updateStatus() })
                toolOptionsRow.addView(makeSmallPillBtn("1:1 Zoom") { canvasView.resetView(true); updateStatus() })
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildFloatingQuickPanel(title: String, isToolPanel: Boolean): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(8))
        }
        val dragHandle = TextView(this).apply {
            text = "$title (drag)"
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setPadding(dp(4), dp(4), dp(4), dp(6))
        }
        var dX = 0f; var dY = 0f
        dragHandle.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> { dX = card.x - ev.rawX; dY = card.y - ev.rawY; true }
                MotionEvent.ACTION_MOVE -> {
                    card.x = (ev.rawX + dX).coerceIn(0f, (rootFrame.width - card.width).coerceAtLeast(1).toFloat())
                    card.y = (ev.rawY + dY).coerceIn(0f, (rootFrame.height - card.height).coerceAtLeast(1).toFloat())
                    true
                }
                else -> false
            }
        }
        card.addView(dragHandle)
        if (isToolPanel) {
            val sizeLabel = TextView(this).apply { text = "Size: ${engine.brushSizePx.toInt()} px"; textSize = 11f; typeface = Typeface.MONOSPACE }
            val sizeSeek = SeekBar(this).apply {
                max = 120; progress = engine.brushSizePx.toInt()
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                        engine.brushSizePx = p.coerceAtLeast(1).toFloat()
                        sizeLabel.text = "Size: ${engine.brushSizePx.toInt()} px"
                    }
                    override fun onStartTrackingTouch(sb: SeekBar?) {}
                    override fun onStopTrackingTouch(sb: SeekBar?) {}
                })
            }
            val opLabel = TextView(this).apply { text = "Opacity: ${engine.brushOpacityPct}%"; textSize = 11f; typeface = Typeface.MONOSPACE }
            val opSeek = SeekBar(this).apply {
                max = 100; progress = engine.brushOpacityPct
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                        engine.brushOpacityPct = p.coerceIn(5, 100)
                        opLabel.text = "Opacity: ${engine.brushOpacityPct}%"
                    }
                    override fun onStartTrackingTouch(sb: SeekBar?) {}
                    override fun onStopTrackingTouch(sb: SeekBar?) {}
                })
            }
            card.addView(sizeLabel); card.addView(sizeSeek); card.addView(opLabel); card.addView(opSeek)
        } else {
            card.addView(makeSmallPillBtn("Open HSV Picker") { openFullColorPicker() })
        }
        return card
    }

    private fun rebuildPaletteRibbon() {
        paletteRibbon.removeAllViews()
        val rows = settings.paletteRows.coerceIn(1, 3)
        val perRow = 8
        for (r in 0 until rows) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val start = (r * perRow) % lastColorSwatches.size
            for (c in 0 until perRow) {
                val color = lastColorSwatches[(start + c) % lastColorSwatches.size]
                val sw = View(this).apply {
                    background = makeSwatchDrawable(color, color == engine.activeColor)
                    setOnClickListener {
                        engine.activeColor = color
                        hapticTick()
                        rebuildPaletteRibbon()
                        updatePaletteFab()
                        updateStatus()
                    }
                    setOnLongClickListener { openFullColorPicker(); true }
                }
                row.addView(sw, LinearLayout.LayoutParams(0, dp(26), 1f).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) })
            }
            paletteRibbon.addView(row)
        }
    }

    private fun updatePaletteFab() {
        val fill = if (Color.alpha(engine.activeColor) == 0) Color.parseColor("#1E293B") else engine.activeColor
        val stroke = Color.parseColor(if (isDarkTheme) "#38BDF8" else "#0891B2")
        paletteFab.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fill)
            setStroke(dp(2).coerceAtLeast(3), stroke)
        }
    }

    private fun rebuildToolbar() {
        toolbarRow.removeAllViews()
        val actionMap: Map<String, Pair<SketchIcons.Kind, () -> Unit>> = mapOf(
            "brush" to (SketchIcons.Kind.BRUSH to { selectTool(SketchEngine.Tool.BRUSH) }),
            "recolor" to (SketchIcons.Kind.RECOLOR to { selectTool(SketchEngine.Tool.RECOLOR) }),
            "eraser" to (SketchIcons.Kind.ERASER to { selectTool(SketchEngine.Tool.ERASER) }),
            "offset_brush" to (SketchIcons.Kind.OFFSET_BRUSH to { selectTool(SketchEngine.Tool.OFFSET_BRUSH) }),
            "eyedropper" to (SketchIcons.Kind.EYEDROPPER to { selectTool(SketchEngine.Tool.EYEDROPPER) }),
            "pan" to (SketchIcons.Kind.PAN to { selectTool(SketchEngine.Tool.PAN) }),
            "fill" to (SketchIcons.Kind.FILL to { selectTool(SketchEngine.Tool.FILL) }),
            "lasso_fill" to (SketchIcons.Kind.LASSO_FILL to { selectTool(SketchEngine.Tool.LASSO_FILL) }),
            "line" to (SketchIcons.Kind.LINE to { selectTool(SketchEngine.Tool.LINE) }),
            "bezier" to (SketchIcons.Kind.LINE to { selectTool(SketchEngine.Tool.BEZIER) }),
            "arrow" to (SketchIcons.Kind.ARROW to { selectTool(SketchEngine.Tool.ARROW) }),
            "shape" to (SketchIcons.Kind.SHAPE to { selectTool(SketchEngine.Tool.SHAPE) }),
            "selection" to (SketchIcons.Kind.SELECTION to { selectTool(SketchEngine.Tool.SELECTION) }),
            "text" to (SketchIcons.Kind.TEXT to { selectTool(SketchEngine.Tool.TEXT) }),
            "image" to (SketchIcons.Kind.IMAGE to { pickFile(REQ_IMPORT_IMAGE, "image/*") }),
            "blur" to (SketchIcons.Kind.BLUR to { selectTool(SketchEngine.Tool.BLUR) }),
            "liquify" to (SketchIcons.Kind.LIQUIFY to { selectTool(SketchEngine.Tool.LIQUIFY) }),
            "mosaic" to (SketchIcons.Kind.MOSAIC to { selectTool(SketchEngine.Tool.MOSAIC) }),
            "gradient" to (SketchIcons.Kind.FILL to { selectTool(SketchEngine.Tool.GRADIENT) }),
            "smudge" to (SketchIcons.Kind.BLUR to { selectTool(SketchEngine.Tool.SMUDGE) }),
            "clone" to (SketchIcons.Kind.EYEDROPPER to { selectTool(SketchEngine.Tool.CLONE) }),
            "magic_wand" to (SketchIcons.Kind.SELECTION to { selectTool(SketchEngine.Tool.MAGIC_WAND) }),
            "layers" to (SketchIcons.Kind.LAYERS to { showLayersSheet() }),
            "tips" to (SketchIcons.Kind.PALETTE to { showBrushStudioSheet() }),
            "symmetry" to (SketchIcons.Kind.SYMMETRY to {
                val modes = SketchBrushEngine.SymmetryMode.values()
                engine.symmetryMode = modes[(engine.symmetryMode.ordinal + 1) % modes.size]
                Toast.makeText(this, "Symmetry: ${engine.symmetryMode.name}", Toast.LENGTH_SHORT).show()
                canvasView.invalidate(); rebuildToolOptionsBar()
            }),
            "grid" to (SketchIcons.Kind.GRID to {
                SketchStudioSheets.showCustomizeToolbarDialog(this, toolbarConfigs, isDarkTheme, onResetOrder = {
                    toolbarConfigs.clear(); initToolbarConfigs(); rebuildToolbar(); saveSketchPrefs()
                }, onChanged = { rebuildToolbar(); saveSketchPrefs() }, registerDialog = { regDlg(it) })
            }),
            "resize" to (SketchIcons.Kind.RESIZE to { showResizeSheet() }),
            "saves" to (SketchIcons.Kind.SAVE to { showSavesSheet() }),
            "export" to (SketchIcons.Kind.EXPORT to { showExportSheet() }),
            "speedpaint" to (SketchIcons.Kind.VIDEO to { showSpeedpaintSheet() }),
            "clear" to (SketchIcons.Kind.CLEAR to {
                engine.clearActiveLayer(); canvasView.invalidate(); updateStatus()
            })
        )
        toolbarConfigs.filter { it.visible && it.pinned }.forEach { cfg ->
            val pair = actionMap[cfg.id] ?: return@forEach
            val btn = makeIconBtn(pair.first, cfg.label, pair.second)
            toolbarRow.addView(btn, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(3) })
        }
    }

    private fun selectTool(tool: SketchEngine.Tool) {
        engine.activeTool = tool
        offsetDrawBtn.visibility = if (tool == SketchEngine.Tool.OFFSET_BRUSH) View.VISIBLE else View.GONE
        polyActionsRow.visibility = if (tool == SketchEngine.Tool.SELECTION && engine.selectionMode == SketchEngine.SelectionMode.POLY_LASSO) View.VISIBLE else View.GONE
        hapticTick()
        rebuildToolOptionsBar()
        updateStatus()
    }

    private fun wireCanvasCallbacks() {
        canvasView.onColorPicked = { c ->
            lastColorSwatches.remove(c)
            lastColorSwatches.add(0, c)
            if (lastColorSwatches.size > 16) lastColorSwatches.removeAt(lastColorSwatches.lastIndex)
            rebuildPaletteRibbon()
            updatePaletteFab()
            updateStatus()
        }
        canvasView.onStatusChanged = { msg -> statusTv.text = msg }
        canvasView.onTwoFingerUndo = { performUndo() }
        canvasView.onHapticTick = { hapticTick() }
        canvasView.onTextTap = { cx, cy -> showTextInsertSheet(cx, cy) }
        canvasView.onViewportChanged = { pct -> zoomBadgeBtn.text = "${pct}%"; updateStatus() }
        canvasView.onTransformStateChanged = { updateTransformActionBar() }
        canvasView.onCanvasEdgeResized = { nw, nh ->
            engine.resizeCanvas(nw, nh, SketchBrushEngine.Anchor.TOP_LEFT, lockAspect = false, scaleContent = false, smoothing = true)
            updateStatus()
            canvasView.invalidate()
        }
    }

    private fun performUndo() {
        if (engine.undo()) {
            hapticTick(); canvasView.invalidate(); updateStatus()
        }
    }

    private fun performRedo() {
        if (engine.redo()) {
            hapticTick(); canvasView.invalidate(); updateStatus()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachHoldRepeat(view: View, isUndo: Boolean) {
        val run = object : Runnable {
            override fun run() {
                if (isUndo) performUndo() else performRedo()
                mainHandler.postDelayed(this, 160L)
            }
        }
        if (isUndo) pendingHoldUndoRunnable = run else pendingHoldRedoRunnable = run
        view.setOnLongClickListener { mainHandler.post(run); true }
        view.setOnTouchListener { _, ev ->
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                mainHandler.removeCallbacks(run)
            }
            false
        }
    }

    private fun toggleBannerMode() {
        canvasView.readOnlyBannerMode = !canvasView.readOnlyBannerMode
        reparentBars()
        updateStatus()
        Toast.makeText(this, if (canvasView.readOnlyBannerMode) "Banner mode ON (Vol Up+Down = Settings)" else "Banner mode OFF", Toast.LENGTH_SHORT).show()
    }

    private fun updateStatus() {
        val zoomPct = (engine.currentZoom() * 100f).toInt()
        val ramMb = SketchMemoryBudget.formatBytes(memoryManager.snapshot().trackedRamBytes)
        val tag = if (canvasView.readOnlyBannerMode) "BANNER" else engine.activeTool.name
        statusTv.text = "$tag · ${engine.canvasWidth}x${engine.canvasHeight} · L${engine.activeLayerIndex + 1}/${engine.layers.size} · $ramMb"
        zoomBadgeBtn.text = "${zoomPct}%"
    }

    private fun applyTheme() {
        val bg = Color.parseColor(if (isDarkTheme) "#000000" else "#F8FAFC")
        val bar = Color.parseColor(if (isDarkTheme) "#0E0E12" else "#FFFFFF")
        val border = Color.parseColor(if (isDarkTheme) "#1E1E26" else "#E2E8F0")
        val fg = Color.parseColor(if (isDarkTheme) "#F8FAFC" else "#0F172A")
        val muted = Color.parseColor(if (isDarkTheme) "#94A3B8" else "#475569")

        rootFrame.setBackgroundColor(bg)
        topBar.setBackgroundColor(bar)
        toolOptionsScroll.setBackgroundColor(bar)
        toolbarScroll.setBackgroundColor(bar)
        paletteRibbon.setBackgroundColor(bar)
        statusTv.setTextColor(muted)
        floatingToolPanel.background = makeRoundedBg(bar, border, 12f)
        floatingColorPanel.background = makeRoundedBg(bar, border, 12f)
        quickLayersPopover.background = makeRoundedBg(Color.argb(242, Color.red(bar), Color.green(bar), Color.blue(bar)), border, 14f)
        transformActionBar.background = makeRoundedBg(Color.argb(235, Color.red(bar), Color.green(bar), Color.blue(bar)), Color.parseColor("#06B6D4"), 12f)
        zoomBadgeBtn.background = makeRoundedBg(Color.argb(215, Color.red(bar), Color.green(bar), Color.blue(bar)), border, 16f)
        zoomBadgeBtn.setTextColor(fg)
        offsetDrawBtn.background = makeRoundedBg(Color.parseColor("#0284C7"), Color.parseColor("#38BDF8"), 14f)
        offsetDrawBtn.setTextColor(Color.WHITE)
        canvasView.isDarkTheme = isDarkTheme
        for (i in 0 until topBar.childCount) {
            val v = topBar.getChildAt(i)
            if (v is LinearLayout && v.childCount > 0 && v.getChildAt(0) is TextView) {
                (v.getChildAt(0) as TextView).setTextColor(fg)
            }
        }
        updatePaletteFab()
        canvasView.invalidate()
    }

    private fun syncSettingsToRuntime() {
        canvasView.checkerBrightness = settings.checkerBrightness
        canvasView.twoFingerZoomEnabled = settings.twoFingerZoom
        canvasView.twoFingerTapUndoEnabled = settings.twoFingerTapUndo
        canvasView.pipetteHoldEnabled = settings.pipetteHoldEnabled
        canvasView.eyedropperHoldMs = settings.eyedropperHoldMs.toLong()
        canvasView.offsetCursorSpeed = settings.offsetCursorSpeed
        canvasView.allowCanvasResizeHandles = settings.allowCanvasResizeHandles
        canvasView.allowPanOutsideTransform = settings.allowPanOutsideTransform
        canvasView.stylusOnlyMode = settings.stylusOnlyMode
        canvasView.setHardwareAccelerationEnabled(settings.hwAccelEnabled)

        floatingToolPanel.visibility = if (settings.showFloatingToolSelector) View.VISIBLE else View.GONE
        floatingColorPanel.visibility = if (settings.showFloatingColorSelector) View.VISIBLE else View.GONE

        if (settings.keepScreenOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val lp = window.attributes
        lp.screenBrightness = if (settings.maxBrightness) 1.0f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = lp
        requestedOrientation = when (settings.orientationMode) {
            "PORTRAIT" -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            "LANDSCAPE" -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        reparentBars()
        rebuildPaletteRibbon()
        rebuildToolbar()
        rebuildToolOptionsBar()
        saveSketchPrefs()
        canvasView.invalidate()
    }

    private fun applyAppLockWindowSecurity() {
        val secure = runCatching { AppLockManager.getInstance(this).shouldUseFlagSecure() }.getOrDefault(false)
        if (secure) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    private fun regDlg(d: Dialog) {
        d.setOnDismissListener { activeDialogs.remove(d) }
        activeDialogs.add(d)
    }

    private fun openFullColorPicker() {
        val d = Dialog(this)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        d.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        val secure = runCatching { AppLockManager.getInstance(this).shouldUseFlagSecure() }.getOrDefault(false)
        if (secure) d.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val bg = Color.parseColor(if (isDarkTheme) "#0E0E12" else "#FFFFFF")
        val stroke = Color.parseColor(if (isDarkTheme) "#262D40" else "#CBD5E1")
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = makeRoundedBg(bg, stroke, 16f)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val picker = SketchColorPickerView(
            context = this,
            initialColor = engine.activeColor,
            backgroundColorRef = engine.backgroundColor,
            recentSwatches = lastColorSwatches,
            customSwatches = customPaletteSwatches,
            isDarkTheme = isDarkTheme,
            onSwapWithBg = {
                val prevFg = engine.activeColor
                engine.activeColor = engine.backgroundColor
                engine.backgroundColor = prevFg
                engine.backgroundOpacity = if (Color.alpha(prevFg) == 0) 0 else 255
                canvasView.invalidate(); updatePaletteFab(); d.dismiss()
            }
        ) { col ->
            engine.activeColor = col
            updatePaletteFab()
            updateStatus()
        }
        box.addView(picker)
        box.addView(makeFullBtn("Apply Color") {
            val c = picker.getSelectedColor()
            engine.activeColor = c
            lastColorSwatches.remove(c)
            lastColorSwatches.add(0, c)
            if (lastColorSwatches.size > 16) lastColorSwatches.removeAt(lastColorSwatches.lastIndex)
            rebuildPaletteRibbon(); updatePaletteFab(); saveSketchPrefs(); d.dismiss()
        })
        d.setContentView(box)
        d.window?.setLayout((resources.displayMetrics.widthPixels * 0.94f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        regDlg(d); d.show()
    }

    private fun showBrushStudioSheet() {
        SketchStudioSheets.showBrushStudioDialog(
            context = this,
            engine = engine,
            isDarkTheme = isDarkTheme,
            checkerBrightness = settings.checkerBrightness,
            favoriteTipIds = favoriteTipIds,
            onTipUpdated = { rebuildToolOptionsBar(); canvasView.invalidate(); saveSketchPrefs() },
            onImportTipTxt = { pickFile(REQ_IMPORT_TIP, "text/*") },
            onExportTipTxt = { createFile(REQ_EXPORT_TIP, "text/plain", "${engine.activeTip.id}.txt") },
            registerDialog = { regDlg(it) }
        )
    }

    private fun showLayersSheet() {
        SketchStudioSheets.showLayersDialog(
            context = this,
            engine = engine,
            isDarkTheme = isDarkTheme,
            onCanvasInvalidated = { canvasView.invalidate(); updateStatus() },
            onPickReferenceImage = { pickFile(REQ_IMPORT_REF, "image/*") },
            registerDialog = { regDlg(it) }
        )
    }

    private fun showResizeSheet() {
        SketchStudioSheets.showResizeDialog(
            context = this,
            engine = engine,
            memoryManager = memoryManager,
            isDarkTheme = isDarkTheme,
            onApplied = { canvasView.resetView(false); updateStatus() },
            registerDialog = { regDlg(it) }
        )
    }

    private fun showSavesSheet() {
        SketchGallerySheet.show(
            context = this,
            engine = engine,
            worker = worker,
            isDarkTheme = isDarkTheme,
            duressDecoy = duressDecoy,
            activeProjectId = activeProjectId,
            activeProjectName = activeProjectName,
            newCanvasPreset = settings.newCanvasPreset,
            onOpenProject = { meta, version ->
                if (duressDecoy) return@show
                worker.execute {
                    val loaded = SketchStorage.loadProject(this, meta.id, version, meta.isAutosave)
                    if (loaded != null) {
                        mainHandler.post {
                            engine.loadProjectBundle(loaded.first, loaded.second)
                            activeProjectId = if (meta.isAutosave) null else meta.id
                            activeProjectName = meta.name
                            canvasView.resetView(false); updateStatus()
                        }
                    }
                }
            },
            onSaveCurrent = { name, saveHist, done ->
                if (duressDecoy) return@show
                val pid = activeProjectId
                val prebuilt = engine.capturePrebuiltSavePayload(pid ?: ("sk_" + System.currentTimeMillis().toString().takeLast(6)), name, saveHist)
                worker.execute {
                    val saved = SketchStorage.saveProject(this, prebuilt.projectId, name, engine, saveHist, prebuiltPayload = prebuilt)
                    if (saved != null && !duressDecoy && settings.safMirrorTreeUri.isNotBlank()) {
                        mirrorProjectToSafTree(saved.name)
                    }
                    mainHandler.post {
                        if (saved != null) { activeProjectId = saved.id; activeProjectName = saved.name }
                        Toast.makeText(this, if (saved != null) "Saved $name" else "Save failed", Toast.LENGTH_SHORT).show()
                        done()
                    }
                }
            },
            onCreateNewCanvas = { cw, ch, _ ->
                engine.dispose()
                engine = SketchEngine(cacheDir, memoryManager, cw, ch).apply { backgroundExecutor = worker }
                canvasView = SketchCanvasView(this, engine).apply {
                    isDarkTheme = this@SketchMiniActivity.isDarkTheme
                }
                canvasHost.removeViewAt(0)
                canvasHost.addView(canvasView, 0, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                wireCanvasCallbacks()
                syncSettingsToRuntime()
                activeProjectId = null
                activeProjectName = "Untitled Sketch"
                canvasView.resetView(false)
                updateStatus()
            },
            onExportProjectZip = { meta ->
                worker.execute {
                    val loaded = SketchStorage.loadProject(this, meta.id, 1, false)
                    if (loaded != null) {
                        mainHandler.post {
                            engine.loadProjectBundle(loaded.first, loaded.second)
                            activeProjectId = meta.id; activeProjectName = meta.name
                            createFile(REQ_EXPORT_ZIP, "application/zip", "${meta.name}.zip")
                        }
                    }
                }
            },
            onExportProjectOra = { meta ->
                worker.execute {
                    val loaded = SketchStorage.loadProject(this, meta.id, 1, false)
                    if (loaded != null) {
                        mainHandler.post {
                            engine.loadProjectBundle(loaded.first, loaded.second)
                            activeProjectId = meta.id; activeProjectName = meta.name
                            createFile(REQ_EXPORT_ORA, "application/octet-stream", "${meta.name}.ora")
                        }
                    }
                }
            },
            registerDialog = { regDlg(it) }
        )
    }

    private fun showExportSheet() {
        SketchStudioSheets.showExportDialog(
            context = this,
            engine = engine,
            isDarkTheme = isDarkTheme,
            activeProjectName = activeProjectName,
            duressDecoy = duressDecoy,
            onExportRaster = { asJpeg, transparentPng, jpegQuality, pxScale, cropToSel ->
                exportRasterFlow(asJpeg, transparentPng, jpegQuality, pxScale, cropToSel)
            },
            onExportPdf = { createFile(REQ_EXPORT_PDF, "application/pdf", "${activeProjectName}.pdf") },
            onExportOra = { createFile(REQ_EXPORT_ORA, "application/octet-stream", "${activeProjectName}.ora") },
            onImportOra = { pickFile(REQ_IMPORT_ORA, "*/*") },
            onExportZip = { incHist ->
                pendingZipIncludeHistory = incHist
                createFile(REQ_EXPORT_ZIP, "application/zip", "${activeProjectName}.zip")
            },
            onExportBatchZip = { createFile(REQ_EXPORT_BATCH_ZIP, "application/zip", "ferrite_sketches_batch.zip") },
            onImportZip = { pickFile(REQ_IMPORT_ZIP, "application/zip") },
            onShareGeneric = { shareGenericImage() },
            onSendToFerriteChat = { sendToFerriteChat() },
            registerDialog = { regDlg(it) }
        )
    }

    private fun showSpeedpaintSheet() {
        SketchStudioSheets.showSpeedpaintDialog(
            context = this,
            engine = engine,
            worker = worker,
            isDarkTheme = isDarkTheme,
            cancelHolder = exportSpeedpaintCancel,
            onShareVideo = { file ->
                val uri = runCatching {
                    FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
                }.getOrNull() ?: return@showSpeedpaintDialog
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = "video/mp4"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(share, "Share Speedpaint"))
            },
            registerDialog = { regDlg(it) },
            onShareGif = { file ->
                if (!duressDecoy) {
                    runCatching {
                        com.example.floatingvolume.AsmModelOrchestrator.getInstance(this).libraryStore.registerOrUpdate(
                            com.example.floatingvolume.LibraryEntry(
                                id = file.name,
                                canonicalPathOrUri = file.absolutePath,
                                title = file.nameWithoutExtension,
                                category = com.example.floatingvolume.LibraryCategory.VIDEO,
                                sourceModule = "sketch_speedpaint",
                                mimeType = "image/gif",
                                sizeBytes = file.length(),
                                createdAtMs = System.currentTimeMillis(),
                                tags = listOf("sketch", "timelapse", "gif")
                            )
                        )
                    }
                }
                val uri = runCatching {
                    FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
                }.getOrNull() ?: return@showSpeedpaintDialog
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = "image/gif"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(share, "Share Animated GIF"))
            }
        )
    }

    private fun openSettingsSheet() {
        SketchSettingsSheet.show(
            context = this,
            engine = engine,
            state = settings,
            isDarkTheme = isDarkTheme,
            recentColors = lastColorSwatches,
            onStateChanged = { syncSettingsToRuntime() },
            onOpenBrushStudio = { showBrushStudioSheet() },
            onSwapColors = {
                val fg = engine.activeColor
                engine.activeColor = engine.backgroundColor
                engine.backgroundColor = fg
                engine.backgroundOpacity = if (Color.alpha(fg) == 0) 0 else 255
                updatePaletteFab(); canvasView.invalidate()
            },
            onTriggerEinkFlash = { canvasView.triggerEinkFlash() },
            onImportSettingsTxt = { pickFile(REQ_IMPORT_SETTINGS, "text/*") },
            onExportSettingsTxt = { createFile(REQ_EXPORT_SETTINGS, "text/plain", "ferrite_sketch_settings.txt") },
            onResetAllSettings = {
                applySettingsMap(emptyMap())
                settings.buttonShapeName = "SQUIRCLE"; settings.checkerBrightness = 50
                settings.paletteRows = 1; settings.paletteAtTop = false; settings.placeToolStripAtTop = false
                settings.autosaveCount = 6; settings.autoOpenLast = false; settings.ferriteWatermark = false
                settings.safMirrorTreeUri = ""
                syncSettingsToRuntime()
                Toast.makeText(this, "Settings reset to defaults", Toast.LENGTH_SHORT).show()
            },
            registerDialog = { regDlg(it) },
            onPickSafMirrorTree = if (duressDecoy) null else ({
                runCatching {
                    val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                    }
                    startActivityForResult(i, REQ_PICK_SAF_MIRROR_TREE)
                }.onFailure {
                    Toast.makeText(this, "No folder picker available", Toast.LENGTH_SHORT).show()
                }
            }),
            onClearSafMirrorTree = {
                settings.safMirrorTreeUri = ""
                saveSketchPrefs()
                Toast.makeText(this, "SAF backup mirror disabled", Toast.LENGTH_SHORT).show()
            }
        )
    }

    private fun mirrorProjectToSafTree(projectName: String) {
        if (duressDecoy || settings.safMirrorTreeUri.isBlank()) return
        runCatching {
            val treeUri = Uri.parse(settings.safMirrorTreeUri)
            val parentDocId = DocumentsContract.getTreeDocumentId(treeUri)
            val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, parentDocId)
            val safeName = projectName.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "sketch" } + ".zip"
            val docUri = DocumentsContract.createDocument(contentResolver, parentDocUri, "application/zip", safeName) ?: return
            contentResolver.openOutputStream(docUri)?.use { out ->
                SketchStorage.writeBundleZip(engine.exportProjectBundle(activeProjectId ?: "mirror", projectName, includeHistory = false), out)
            }
        }
    }

    private fun showTextInsertSheet(cx: Float, cy: Float) {
        val d = Dialog(this)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        d.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        val bg = Color.parseColor(if (isDarkTheme) "#0E0E12" else "#FFFFFF")
        val stroke = Color.parseColor(if (isDarkTheme) "#262D40" else "#CBD5E1")
        val fg = Color.parseColor(if (isDarkTheme) "#F8FAFC" else "#0F172A")
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = makeRoundedBg(bg, stroke, 16f); setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val et = EditText(this).apply { setText(engine.lastText); hint = "Enter text"; setTextColor(fg) }
        val outlineCb = CheckBox(this).apply { text = "Text outline"; isChecked = engine.textOutline; setTextColor(fg) }
        val frameCb = CheckBox(this).apply { text = "Background pill frame"; isChecked = Color.alpha(engine.textFrameColor) > 0; setTextColor(fg) }
        box.addView(TextView(this).apply { text = "Interactive Text"; textSize = 15f; typeface = Typeface.DEFAULT_BOLD; setTextColor(fg) })
        box.addView(et); box.addView(outlineCb); box.addView(frameCb)
        box.addView(makeFullBtn("Stage on Canvas (Drag / Scale / Rotate)") {
            engine.textOutline = outlineCb.isChecked
            engine.textFrameColor = if (frameCb.isChecked) Color.argb(180, 14, 14, 18) else Color.TRANSPARENT
            engine.startInteractiveText(et.text.toString(), cx, cy)
            updateTransformActionBar()
            canvasView.invalidate()
            d.dismiss()
        })
        box.addView(makeFullBtn("Import Custom Font (.ttf / .otf / .zip)") { d.dismiss(); pickFile(REQ_IMPORT_FONT, "*/*") })
        d.setContentView(box); regDlg(d); d.show()
    }

    private fun showRamModal() {
        val d = Dialog(this)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        d.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        val bg = Color.parseColor(if (isDarkTheme) "#0E0E12" else "#FFFFFF")
        val stroke = Color.parseColor(if (isDarkTheme) "#262D40" else "#CBD5E1")
        val fg = Color.parseColor(if (isDarkTheme) "#F8FAFC" else "#0F172A")
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = makeRoundedBg(bg, stroke, 16f); setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        box.addView(TextView(this).apply { text = "RAM Breakdown"; textSize = 15.5f; typeface = Typeface.DEFAULT_BOLD; setTextColor(fg) })
        val tv = TextView(this).apply {
            text = memoryManager.buildReportText(); typeface = Typeface.MONOSPACE; fontFeatureSettings = "tnum"
            textSize = 11.5f; setTextColor(Color.parseColor(if (isDarkTheme) "#CBD5E1" else "#334155")); setPadding(0, dp(6), 0, dp(10))
        }
        box.addView(tv)
        box.addView(makeFullBtn("Release Caches & Spill Undo") { memoryManager.releaseCaches(); tv.text = memoryManager.buildReportText(); updateStatus() })
        box.addView(makeFullBtn("Done") { d.dismiss() })
        d.setContentView(box); d.window?.setLayout((resources.displayMetrics.widthPixels * 0.92f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        regDlg(d); d.show()
    }

    private fun buildPreparedExportBitmap(req: SafExportRequest): Bitmap {
        val base = if (req.transparentPng && !req.asJpeg) {
            engine.getCompositeBitmap().copy(Bitmap.Config.ARGB_8888, false)
        } else {
            engine.renderFlattenedWithBackground()
        }
        val sel = if (req.cropToSelection) engine.selection else null
        val cropped = if (sel != null) {
            val b = sel.bounds
            val r = Rect(b.left.toInt(), b.top.toInt(), b.right.toInt(), b.bottom.toInt())
            SketchStorage.exportFragment(base, r, null, null, nearestNeighbor = engine.pixelArtMode).also {
                if (it !== base && !base.isRecycled) base.recycle()
            }
        } else base
        val outBmp = if (req.pixelScale > 1) {
            val (pw, ph) = SketchBrushEngine.computePixelArtExportSize(cropped.width, cropped.height, req.pixelScale)
            Bitmap.createScaledBitmap(cropped, pw, ph, false).also { if (it !== cropped && !cropped.isRecycled) cropped.recycle() }
        } else cropped
        return outBmp
    }

    private fun exportRasterFlow(asJpeg: Boolean, transparentPng: Boolean, jpegQuality: Int, pxScale: Int, cropToSel: Boolean) {
        val req = SafExportRequest(asJpeg, transparentPng, jpegQuality, pxScale, cropToSel)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            pendingSafExport = req
            val ext = if (asJpeg) "jpg" else "png"
            val mime = if (asJpeg) "image/jpeg" else "image/png"
            createFile(REQ_EXPORT_SAF_RASTER, mime, "${activeProjectName}.${ext}")
            return
        }
        worker.execute {
            val outBmp = buildPreparedExportBitmap(req)
            val uri = SketchStorage.exportMediaStoreImage(
                context = this,
                bitmap = outBmp,
                baseName = activeProjectName,
                asJpeg = asJpeg,
                jpegQuality = jpegQuality,
                bgColor = engine.backgroundColor,
                bgOpacity = engine.backgroundOpacity
            )
            if (!outBmp.isRecycled) outBmp.recycle()
            mainHandler.post {
                Toast.makeText(this, if (uri != null) "Saved to Pictures/FerriteSketch" else "Export failed", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun shareGenericImage() {
        worker.execute {
            val flat = engine.renderFlattenedWithBackground()
            val outFile = File(cacheDir, "ferrite_sketch_share.png")
            val ok = runCatching {
                outFile.outputStream().use { out ->
                    SketchStorage.exportToStream(flat, out, asJpeg = false)
                }
            }.getOrDefault(false)
            if (!flat.isRecycled) flat.recycle()
            val uri = if (ok) runCatching { FileProvider.getUriForFile(this, "${packageName}.fileprovider", outFile) }.getOrNull() else null
            mainHandler.post {
                if (uri != null) {
                    val share = Intent(Intent.ACTION_SEND).apply {
                        type = "image/png"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(share, "Share Sketch"))
                } else {
                    Toast.makeText(this, "Could not prepare share image", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun sendToFerriteChat() {
        if (!BuildConfig.IS_FULL_EDITION || duressDecoy) {
            shareGenericImage()
            return
        }
        worker.execute {
            val flat = engine.renderFlattenedWithBackground()
            val outFile = File(cacheDir, "ferrite_sketch_chat_ocr.png")
            val ok = runCatching {
                outFile.outputStream().use { out ->
                    SketchStorage.exportToStream(flat, out, asJpeg = false)
                }
            }.getOrDefault(false)
            if (!flat.isRecycled) flat.recycle()
            val uri = if (ok) runCatching { FileProvider.getUriForFile(this, "${packageName}.fileprovider", outFile) }.getOrNull() else null
            mainHandler.post {
                if (uri != null) {
                    markReturnToken()
                    val chatIntent = Intent(this, MainActivity::class.java).apply {
                        putExtra(MainActivity.EXTRA_ATTACH_SKETCH_URI, uri.toString())
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    }
                    startActivity(chatIntent)
                    finish()
                } else {
                    Toast.makeText(this, "Could not attach image to Ferrite Chat", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (settings.volumeShortcuts) {
            if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                volUpDown = true
                if (volDownDown) { openSettingsSheet(); return true }
                if (!canvasView.readOnlyBannerMode) { performUndo(); return true }
            }
            if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
                volDownDown = true
                if (volUpDown) { openSettingsSheet(); return true }
                if (!canvasView.readOnlyBannerMode) { performRedo(); return true }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) volUpDown = false
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) volDownDown = false
        return super.onKeyUp(keyCode, event)
    }

    private fun pickFile(reqCode: Int, mime: String) {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = mime }
        startActivityForResult(i, reqCode)
    }

    private fun createFile(reqCode: Int, mime: String, defaultName: String) {
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = mime; putExtra(Intent.EXTRA_TITLE, defaultName)
        }
        startActivityForResult(i, reqCode)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != Activity.RESULT_OK) return
        val uri = data?.data ?: return
        if (requestCode == REQ_PICK_SAF_MIRROR_TREE) {
            if (!duressDecoy) {
                runCatching {
                    val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    contentResolver.takePersistableUriPermission(uri, flags)
                }
                settings.safMirrorTreeUri = uri.toString()
                saveSketchPrefs()
                Toast.makeText(this, "SAF backup mirror enabled", Toast.LENGTH_SHORT).show()
            }
            return
        }
        worker.execute {
            when (requestCode) {
                REQ_IMPORT_IMAGE -> {
                    val ok = engine.startInteractiveImageFromUri(this, uri, cropToFill = false, roundedCorners = false, removeBg = false)
                    mainHandler.post { updateTransformActionBar(); canvasView.invalidate(); toastResult(ok, "Position image & tap ✓ Apply", "Image failed") }
                }
                REQ_IMPORT_REF -> {
                    val ok = engine.setReferenceImageFromUri(this, uri)
                    mainHandler.post { canvasView.invalidate(); toastResult(ok, "Reference overlay active (excluded from export)", "Could not load ref") }
                }
                REQ_IMPORT_ZIP -> {
                    val bundle = contentResolver.openInputStream(uri)?.use { SketchStorage.readBundleZip(it) }
                    mainHandler.post {
                        if (bundle != null) { engine.loadProjectBundle(bundle); canvasView.resetView(false); updateStatus() }
                        toastResult(bundle != null, "Imported ZIP", "Invalid or oversized ZIP")
                    }
                }
                REQ_IMPORT_ORA -> {
                    val avail = memoryManager.snapshot().heapFreeBytes
                    val res = contentResolver.openInputStream(uri)?.use { SketchStorage.importOpenRaster(it, avail) }
                    mainHandler.post {
                        res?.onSuccess { b -> engine.loadProjectBundle(b); canvasView.resetView(false); updateStatus() }
                        toastResult(res?.isSuccess == true, "Imported .ora", res?.exceptionOrNull()?.message ?: "ORA failed")
                    }
                }
                REQ_IMPORT_FONT -> {
                    val loadedTf = runCatching {
                        val tmp = File(cacheDir, "sketch_font_${System.currentTimeMillis()}.ttf")
                        contentResolver.openInputStream(uri)?.use { input ->
                            if (uri.toString().lowercase(Locale.ROOT).endsWith(".zip")) {
                                ZipInputStream(input).use { zis ->
                                    var e = zis.nextEntry
                                    while (e != null) {
                                        if (e.name.lowercase(Locale.ROOT).endsWith(".ttf") || e.name.lowercase(Locale.ROOT).endsWith(".otf")) {
                                            tmp.outputStream().use { zis.copyTo(it) }; break
                                        }
                                        e = zis.nextEntry
                                    }
                                }
                            } else tmp.outputStream().use { input.copyTo(it) }
                        }
                        if (tmp.length() > 0L) Typeface.createFromFile(tmp) else null
                    }.getOrNull()
                    mainHandler.post {
                        if (loadedTf != null) engine.activeTypeface = loadedTf
                        toastResult(loadedTf != null, "Font loaded", "Invalid font")
                    }
                }
                REQ_IMPORT_TIP -> {
                    val raw = contentResolver.openInputStream(uri)?.use { it.bufferedReader().readText() }
                    val tip = raw?.let { SketchBrushEngine.parseTipFromTxt(it) }
                    mainHandler.post {
                        if (tip != null) { engine.customTips.add(tip); engine.activeTip = tip }
                        toastResult(tip != null, "Brush tip imported", "Invalid or >4 MiB tip")
                    }
                }
                REQ_IMPORT_SETTINGS -> {
                    val raw = contentResolver.openInputStream(uri)?.use { it.bufferedReader().readText() }
                    val map = raw?.let { SketchStorage.parseSettingsTxt(it) } ?: emptyMap()
                    mainHandler.post { applySettingsMap(map); toastResult(map.isNotEmpty(), "Settings imported", "No settings found") }
                }
                REQ_EXPORT_ZIP -> {
                    val ok = runCatching {
                        contentResolver.openOutputStream(uri)?.use { out ->
                            SketchStorage.writeBundleZip(engine.exportProjectBundle(activeProjectId ?: "exp", activeProjectName, pendingZipIncludeHistory), out)
                        } != null
                    }.getOrDefault(false)
                    mainHandler.post { toastResult(ok, "Exported ZIP", "Export failed") }
                }
                REQ_EXPORT_BATCH_ZIP -> {
                    val n = if (duressDecoy) 0 else runCatching { contentResolver.openOutputStream(uri)?.use { SketchStorage.exportBatchZip(this, it) } ?: 0 }.getOrDefault(0)
                    mainHandler.post { toastResult(n > 0, "Exported $n projects", "No saved projects") }
                }
                REQ_EXPORT_ORA -> {
                    val ok = runCatching {
                        contentResolver.openOutputStream(uri)?.use { out ->
                            SketchStorage.exportOpenRaster(engine.exportProjectBundle(activeProjectId ?: "ora", activeProjectName), out)
                        } != null
                    }.getOrDefault(false)
                    mainHandler.post { toastResult(ok, "Exported .ora", "ORA export failed") }
                }
                REQ_EXPORT_PDF -> {
                    val ok = runCatching {
                        val flat = engine.renderFlattenedWithBackground()
                        val res = contentResolver.openOutputStream(uri)?.use { SketchStorage.exportSinglePagePdf(flat, it) } == true
                        if (!flat.isRecycled) flat.recycle()
                        res
                    }.getOrDefault(false)
                    mainHandler.post { toastResult(ok, "Exported PDF", "PDF export failed") }
                }
                REQ_EXPORT_TIP -> {
                    val ok = runCatching {
                        contentResolver.openOutputStream(uri)?.use { it.write(SketchBrushEngine.serializeTipToTxt(engine.activeTip).toByteArray(Charsets.UTF_8)) } != null
                    }.getOrDefault(false)
                    mainHandler.post { toastResult(ok, "Brush tip exported", "Export failed") }
                }
                REQ_EXPORT_SETTINGS -> {
                    val ok = runCatching {
                        contentResolver.openOutputStream(uri)?.use { it.write(SketchStorage.exportSettingsTxt(snapshotSettingsMap()).toByteArray(Charsets.UTF_8)) } != null
                    }.getOrDefault(false)
                    mainHandler.post { toastResult(ok, "Settings exported", "Export failed") }
                }
                REQ_EXPORT_SAF_RASTER -> {
                    val req = pendingSafExport
                    pendingSafExport = null
                    val ok = if (req != null) {
                        val bmp = buildPreparedExportBitmap(req)
                        val res = runCatching {
                            contentResolver.openOutputStream(uri)?.use { out ->
                                SketchStorage.exportToStream(bmp, out, req.asJpeg, req.jpegQuality, engine.backgroundColor, engine.backgroundOpacity)
                            } == true
                        }.getOrDefault(false)
                        if (!bmp.isRecycled) bmp.recycle()
                        res
                    } else false
                    mainHandler.post { toastResult(ok, "Image saved", "Save failed") }
                }
            }
        }
    }

    private fun toastResult(ok: Boolean, okMsg: String, failMsg: String) {
        Toast.makeText(this, if (ok) okMsg else failMsg, Toast.LENGTH_SHORT).show()
    }

    private fun snapshotSettingsMap(): Map<String, String> = mapOf(
        "buttonShape" to settings.buttonShapeName,
        "checkerBrightness" to settings.checkerBrightness.toString(),
        "hwAccelEnabled" to settings.hwAccelEnabled.toString(),
        "keepScreenOn" to settings.keepScreenOn.toString(),
        "maxBrightness" to settings.maxBrightness.toString(),
        "backKeyUndo" to settings.backKeyUndo.toString(),
        "twoFingerZoom" to settings.twoFingerZoom.toString(),
        "twoFingerTapUndo" to settings.twoFingerTapUndo.toString(),
        "pipetteHoldEnabled" to settings.pipetteHoldEnabled.toString(),
        "eyedropperHoldMs" to settings.eyedropperHoldMs.toString(),
        "volumeShortcuts" to settings.volumeShortcuts.toString(),
        "offsetCursorSpeed" to settings.offsetCursorSpeed.toString(),
        "paletteRows" to settings.paletteRows.toString(),
        "paletteAtTop" to settings.paletteAtTop.toString(),
        "placeToolStripAtTop" to settings.placeToolStripAtTop.toString(),
        "autosaveCount" to settings.autosaveCount.toString(),
        "autoOpenLast" to settings.autoOpenLast.toString(),
        "orientationMode" to settings.orientationMode,
        "rotationLocked" to engine.rotationLocked.toString(),
        "safMirrorTreeUri" to settings.safMirrorTreeUri
    )

    private fun applySettingsMap(map: Map<String, String>) {
        map["buttonShape"]?.let { settings.buttonShapeName = it }
        map["checkerBrightness"]?.toIntOrNull()?.let { settings.checkerBrightness = it.coerceIn(0, 100) }
        map["hwAccelEnabled"]?.toBooleanStrictOrNull()?.let { settings.hwAccelEnabled = it }
        map["keepScreenOn"]?.toBooleanStrictOrNull()?.let { settings.keepScreenOn = it }
        map["maxBrightness"]?.toBooleanStrictOrNull()?.let { settings.maxBrightness = it }
        map["backKeyUndo"]?.toBooleanStrictOrNull()?.let { settings.backKeyUndo = it }
        map["twoFingerZoom"]?.toBooleanStrictOrNull()?.let { settings.twoFingerZoom = it }
        map["twoFingerTapUndo"]?.toBooleanStrictOrNull()?.let { settings.twoFingerTapUndo = it }
        map["pipetteHoldEnabled"]?.toBooleanStrictOrNull()?.let { settings.pipetteHoldEnabled = it }
        map["eyedropperHoldMs"]?.toIntOrNull()?.let { settings.eyedropperHoldMs = it.coerceIn(250, 1200) }
        map["volumeShortcuts"]?.toBooleanStrictOrNull()?.let { settings.volumeShortcuts = it }
        map["offsetCursorSpeed"]?.toFloatOrNull()?.let { settings.offsetCursorSpeed = it.coerceIn(0.4f, 2.2f) }
        map["paletteRows"]?.toIntOrNull()?.let { settings.paletteRows = it.coerceIn(1, 3) }
        map["paletteAtTop"]?.toBooleanStrictOrNull()?.let { settings.paletteAtTop = it }
        map["placeToolStripAtTop"]?.toBooleanStrictOrNull()?.let { settings.placeToolStripAtTop = it }
        map["autosaveCount"]?.toIntOrNull()?.let { settings.autosaveCount = it.coerceIn(0, 20) }
        map["autoOpenLast"]?.toBooleanStrictOrNull()?.let { settings.autoOpenLast = it }
        map["orientationMode"]?.let { settings.orientationMode = it }
        map["rotationLocked"]?.toBooleanStrictOrNull()?.let { engine.rotationLocked = it }
        map["safMirrorTreeUri"]?.let { if (!duressDecoy) settings.safMirrorTreeUri = it }
        syncSettingsToRuntime()
    }

    private fun loadSketchPrefs() {
        val p = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        settings.buttonShapeName = p.getString("btn_shape", "SQUIRCLE") ?: "SQUIRCLE"
        settings.checkerBrightness = p.getInt("checker_bright", 50).coerceIn(0, 100)
        settings.hwAccelEnabled = p.getBoolean("hw_accel", true)
        settings.keepScreenOn = p.getBoolean("keep_on", false)
        settings.maxBrightness = p.getBoolean("max_bright", false)
        settings.backKeyUndo = p.getBoolean("back_undo", false)
        settings.twoFingerZoom = p.getBoolean("two_finger_zoom", true)
        settings.twoFingerTapUndo = p.getBoolean("two_finger_undo", true)
        settings.pipetteHoldEnabled = p.getBoolean("pipette_hold", true)
        settings.eyedropperHoldMs = p.getInt("eyedropper_ms", 520).coerceIn(250, 1200)
        settings.volumeShortcuts = p.getBoolean("vol_shortcuts", true)
        settings.offsetCursorSpeed = p.getFloat("offset_speed", 1.0f).coerceIn(0.4f, 2.2f)
        settings.paletteRows = p.getInt("palette_rows", 1).coerceIn(1, 3)
        settings.paletteAtTop = p.getBoolean("palette_top", false)
        settings.placeToolStripAtTop = p.getBoolean("strip_top", false)
        settings.autosaveCount = p.getInt("autosave_count", 6).coerceIn(0, 20)
        settings.autoOpenLast = p.getBoolean("auto_open_last", false)
        settings.orientationMode = p.getString("orient_mode", "AUTO") ?: "AUTO"
        settings.allowCanvasResizeHandles = p.getBoolean("resize_handles", true)
        settings.allowPanOutsideTransform = p.getBoolean("pan_outside_tf", true)
        settings.hapticsEnabled = p.getBoolean("haptics", true)
        settings.safMirrorTreeUri = if (duressDecoy) "" else (p.getString("saf_mirror_uri", "") ?: "")
    }

    private fun saveSketchPrefs() {
        val ed = getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("btn_shape", settings.buttonShapeName)
            .putInt("checker_bright", settings.checkerBrightness)
            .putBoolean("hw_accel", settings.hwAccelEnabled)
            .putBoolean("keep_on", settings.keepScreenOn)
            .putBoolean("max_bright", settings.maxBrightness)
            .putBoolean("back_undo", settings.backKeyUndo)
            .putBoolean("two_finger_zoom", settings.twoFingerZoom)
            .putBoolean("two_finger_undo", settings.twoFingerTapUndo)
            .putBoolean("pipette_hold", settings.pipetteHoldEnabled)
            .putInt("eyedropper_ms", settings.eyedropperHoldMs)
            .putBoolean("vol_shortcuts", settings.volumeShortcuts)
            .putFloat("offset_speed", settings.offsetCursorSpeed)
            .putInt("palette_rows", settings.paletteRows)
            .putBoolean("palette_top", settings.paletteAtTop)
            .putBoolean("strip_top", settings.placeToolStripAtTop)
            .putInt("autosave_count", settings.autosaveCount)
            .putBoolean("auto_open_last", settings.autoOpenLast)
            .putString("orient_mode", settings.orientationMode)
            .putBoolean("resize_handles", settings.allowCanvasResizeHandles)
            .putBoolean("pan_outside_tf", settings.allowPanOutsideTransform)
            .putBoolean("haptics", settings.hapticsEnabled)
        if (!duressDecoy) {
            ed.putString("saf_mirror_uri", settings.safMirrorTreeUri)
        }
        ed.apply()
    }

    private fun hapticTick() {
        if (settings.hapticsEnabled) rootFrame.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    private fun makeIconBtn(kind: SketchIcons.Kind, desc: String, onClick: () -> Unit): ImageButton =
        ImageButton(this).apply {
            contentDescription = desc
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(10), dp(10), dp(10), dp(10))
            minimumWidth = dp(44)
            minimumHeight = dp(44)
            val tint = Color.parseColor(if (isDarkTheme) "#F8FAFC" else "#0F172A")
            val bg = Color.parseColor(if (isDarkTheme) "#16161D" else "#F1F5F9")
            val stroke = Color.parseColor(if (isDarkTheme) "#262D40" else "#CBD5E1")
            val r = when (settings.buttonShapeName) {
                "CIRCLE" -> 24f
                "RECTANGLE" -> 3f
                else -> 11f
            }
            background = makeRoundedBg(bg, stroke, r)
            setImageDrawable(SketchIcons.create(kind, tint))
            setOnClickListener { onClick() }
        }

    private fun makeFullBtn(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label; isAllCaps = false; textSize = 12.5f
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setPadding(dp(12), dp(8), dp(12), dp(8))
        setTextColor(Color.parseColor(if (isDarkTheme) "#F8FAFC" else "#0F172A"))
        background = makeRoundedBg(Color.parseColor(if (isDarkTheme) "#16161D" else "#F1F5F9"), Color.parseColor(if (isDarkTheme) "#262D40" else "#CBD5E1"), 10f)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(0, dp(3), 0, dp(3)) }
        setOnClickListener { onClick() }
    }

    private fun makeSmallPillBtn(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label; isAllCaps = false; textSize = 10.5f; minHeight = dp(34)
        setPadding(dp(8), dp(3), dp(8), dp(3))
        setTextColor(Color.parseColor(if (isDarkTheme) "#F8FAFC" else "#0F172A"))
        background = makeRoundedBg(Color.parseColor(if (isDarkTheme) "#1C2434" else "#E2E8F0"), Color.parseColor(if (isDarkTheme) "#334155" else "#CBD5E1"), 8f)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(0, dp(2), dp(4), dp(2)) }
        setOnClickListener { onClick() }
    }

    private fun makeSectionLabel(text: String): TextView = TextView(this).apply {
        this.text = text; textSize = 11f; typeface = Typeface.MONOSPACE
        setTextColor(Color.parseColor(if (isDarkTheme) "#94A3B8" else "#475569")); setPadding(0, dp(6), 0, dp(2))
    }

    private fun makeRoundedBg(fillColor: Int, strokeColor: Int, radiusDp: Float): GradientDrawable =
        GradientDrawable().apply {
            setColor(fillColor); setStroke(dp(1).coerceAtLeast(1), strokeColor); cornerRadius = radiusDp * resources.displayMetrics.density
        }

    private fun makeSwatchDrawable(color: Int, selected: Boolean): GradientDrawable =
        GradientDrawable().apply {
            setColor(if (Color.alpha(color) == 0) Color.TRANSPARENT else color)
            setStroke(dp(if (selected) 2 else 1), if (selected) Color.parseColor("#38BDF8") else Color.parseColor("#475569"))
            cornerRadius = 6f * resources.displayMetrics.density
        }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onResume() {
        super.onResume()
        if (!isDarkTheme) {
            isDarkTheme = true
            canvasView.isDarkTheme = true
            applyTheme()
        }
    }

    override fun onPause() {
        super.onPause()
        // Synchronous immutable snapshot BEFORE releaseCachesForBackground() prevents recycled-bitmap crash
        if (!worker.isShutdown && !duressDecoy && settings.autosaveCount > 0 && engine.undoStore.canUndo()) {
            val snapshotName = activeProjectName
            val pid = activeProjectId ?: "auto_last"
            val prebuilt = engine.capturePrebuiltSavePayload(pid, snapshotName, includeHistory = false)
            val maxAuto = settings.autosaveCount
            runCatching {
                worker.execute {
                    SketchStorage.saveProject(this, pid, snapshotName, engine, saveHistory = false, isAutosave = true, maxAutosaves = maxAuto, prebuiltPayload = prebuilt)
                }
            }
        } else if (!worker.isShutdown && settings.autosaveCount == 0) {
            runCatching { worker.execute { SketchStorage.pruneAutosaves(this, 0) } }
        }
        engine.releaseCachesForBackground()
    }

    override fun onStop() {
        super.onStop()
        if (!isFinishing) clearReturnToken()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (TrimMemoryCompat.shouldTrimBackgroundCaches(level)) {
            memoryManager.releaseCaches()
        }
    }

    override fun onDestroy() {
        MemoryCoordinator.unregisterParticipant("sketch_mini")
        exportSpeedpaintCancel.set(true)
        pendingHoldUndoRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingHoldRedoRunnable?.let { mainHandler.removeCallbacks(it) }
        activeDialogs.toList().forEach { runCatching { it.dismiss() } }
        activeDialogs.clear()
        worker.shutdown()
        runCatching { worker.awaitTermination(800L, TimeUnit.MILLISECONDS) }
        worker.shutdownNow()
        engine.dispose()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_SOURCE_URI = "ferrite_sketch_source_uri"
        private const val RETURN_TOKEN_WINDOW_MS = 2_500L

        @Volatile private var returnTokenElapsedMs: Long = 0L

        fun markReturnToken(nowElapsedMs: Long = SystemClock.elapsedRealtime()) {
            returnTokenElapsedMs = nowElapsedMs
        }

        fun consumeValidReturnToken(nowElapsedMs: Long): Boolean {
            val t = returnTokenElapsedMs
            returnTokenElapsedMs = 0L
            return t > 0L && (nowElapsedMs - t) in 0L..RETURN_TOKEN_WINDOW_MS
        }

        fun clearReturnToken() {
            returnTokenElapsedMs = 0L
        }
    }
}
