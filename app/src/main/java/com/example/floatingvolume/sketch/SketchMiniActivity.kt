package com.example.floatingvolume.sketch

import com.example.floatingvolume.AppLockManager
import com.example.floatingvolume.BuildConfig
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream

/**
 * Ferrite Sketch: 100% self-contained, ultra-lightweight original raster drawing mini-app.
 * - Zero XML layout inflation bloat (all programmatic Views + Canvas-drawn vector icons).
 * - 0 MB standby RAM (allocates bitmaps/caches only while open; full recycle onDestroy()).
 * - Zero added permissions (MediaStore + SAF documents only).
 * - Full AMOLED Dark + Light Mode parity synced with Ferrite preferences.
 */
class SketchMiniActivity : AppCompatActivity() {

    enum class ButtonShape { CIRCLE, SQUARE, SQUIRCLE }

    private val PREFS = "ferrite_sketch_prefs"
    private val REQ_IMPORT_IMAGE = 7101
    private val REQ_IMPORT_ZIP = 7102
    private val REQ_IMPORT_ORA = 7103
    private val REQ_IMPORT_FONT = 7104
    private val REQ_IMPORT_TIP = 7105
    private val REQ_IMPORT_SETTINGS = 7106
    private val REQ_EXPORT_ZIP = 7201
    private val REQ_EXPORT_BATCH_ZIP = 7202
    private val REQ_EXPORT_ORA = 7203
    private val REQ_EXPORT_PDF = 7204
    private val REQ_EXPORT_TIP = 7205
    private val REQ_EXPORT_SETTINGS = 7206

    private lateinit var memoryManager: SketchMemoryManager
    private lateinit var engine: SketchEngine
    private lateinit var canvasView: SketchCanvasView
    private lateinit var rootFrame: FrameLayout
    private lateinit var topBar: LinearLayout
    private lateinit var statusTv: TextView
    private lateinit var paletteRibbon: LinearLayout
    private lateinit var toolbarScroll: HorizontalScrollView
    private lateinit var toolbarRow: LinearLayout
    private lateinit var floatingToolPanel: LinearLayout
    private lateinit var floatingColorPanel: LinearLayout
    private lateinit var offsetDrawBtn: Button
    private lateinit var polyActionsRow: LinearLayout

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ferrite-sketch-io").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeProjectId: String? = null
    private var activeProjectName: String = "Untitled Sketch"
    private var isDarkTheme = true
    private var buttonShape = ButtonShape.SQUIRCLE
    private var hwAccelEnabled = true
    private var keepScreenOn = false
    private var maxBrightness = false
    private var backKeyUndo = false
    private var volumeShortcuts = true
    private var hapticsEnabled = true
    private var paletteRows = 1 // 1 or 3
    private var paletteAtTop = false
    private var autosaveCount = 6
    private var autoOpenLast = false
    private var lastColorSwatches = mutableListOf(
        Color.parseColor("#FFFFFF"), Color.parseColor("#0F172A"), Color.parseColor("#EF4444"),
        Color.parseColor("#F59E0B"), Color.parseColor("#22C55E"), Color.parseColor("#06B6D4"),
        Color.parseColor("#38BDF8"), Color.parseColor("#3B82F6"), Color.parseColor("#A855F7"),
        Color.parseColor("#EC4899"), Color.parseColor("#94A3B8"), Color.TRANSPARENT
    )
    private var volUpDown = false
    private var volDownDown = false
    private var pendingHoldUndoRunnable: Runnable? = null
    private var pendingHoldRedoRunnable: Runnable? = null
    private var exportSpeedpaintCancel: AtomicBoolean? = null
    private val activeDialogs = mutableListOf<Dialog>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }

        val mainPrefs = getSharedPreferences("floating_volume_prefs", Context.MODE_PRIVATE)
        isDarkTheme = mainPrefs.getBoolean("dark_mode", true)
        loadSketchPrefs()

        memoryManager = SketchMemoryManager(this)
        engine = SketchEngine(cacheDir, memoryManager, 1080, 1080)
        canvasView = SketchCanvasView(this, engine).apply {
            isDarkTheme = this@SketchMiniActivity.isDarkTheme
            setHardwareAccelerationEnabled(hwAccelEnabled)
        }

        applyAppLockWindowSecurity()
        buildUi()
        wireCanvasCallbacks()
        applyTheme()
        applyWindowOptions()

        // Predictive back support
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (backKeyUndo && engine.undoStore.canUndo()) {
                    performUndo()
                    return
                }
                markReturnToken()
                finish()
            }
        })

        // Optional Ferrite screenshot URI annotation handoff
        val incomingUri = intent?.getStringExtra(EXTRA_SOURCE_URI)?.let { runCatching { Uri.parse(it) }.getOrNull() }
            ?: intent?.data
        if (incomingUri != null) {
            worker.execute {
                val ok = engine.insertImageFromUri(this, incomingUri, cropToFill = false, roundedCorners = false, removeBg = false)
                mainHandler.post {
                    canvasView.invalidate()
                    statusTv.text = if (ok) "Loaded screenshot" else "Could not open image"
                }
            }
        } else if (autoOpenLast) {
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

    private fun buildUi() {
        rootFrame = FrameLayout(this)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Top Bar (48dp+ touch targets)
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
            text = "1080x1080 · 100%"
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            maxLines = 1
        }
        titleCol.addView(titleTv)
        titleCol.addView(statusTv)

        val undoBtn = makeIconBtn(SketchIcons.Kind.UNDO, "Undo (hold for multi-step)") { performUndo() }
        attachHoldRepeat(undoBtn, true)
        val redoBtn = makeIconBtn(SketchIcons.Kind.REDO, "Redo (hold for multi-step)") { performRedo() }
        attachHoldRepeat(redoBtn, false)
        val ramBtn = makeIconBtn(SketchIcons.Kind.MEMORY, "RAM breakdown") { showRamModal() }
        val bannerBtn = makeIconBtn(SketchIcons.Kind.BANNER, "Read-only Banner mode") { toggleBannerMode() }
        val menuBtn = makeIconBtn(SketchIcons.Kind.SETTINGS, "Sketch menu") { showMainMenuSheet() }

        topBar.addView(backBtn)
        topBar.addView(titleCol)
        topBar.addView(undoBtn)
        topBar.addView(redoBtn)
        topBar.addView(ramBtn)
        topBar.addView(bannerBtn)
        topBar.addView(menuBtn)

        // Customizable Palette Ribbon
        paletteRibbon = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(2), dp(6), dp(2))
        }
        rebuildPaletteRibbon()

        // Canvas host
        val canvasHost = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        canvasHost.addView(canvasView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Floating Offset-Cursor Draw trigger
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
        polyActionsRow.addView(makeSmallPillBtn("Undo Point") {
            if (engine.polyLassoPoints.isNotEmpty()) engine.polyLassoPoints.removeAt(engine.polyLassoPoints.lastIndex)
            canvasView.invalidate()
        })
        polyActionsRow.addView(makeSmallPillBtn("Reset") {
            engine.polyLassoPoints.clear()
            canvasView.invalidate()
        })
        polyActionsRow.addView(makeSmallPillBtn("Capture") {
            if (engine.polyLassoPoints.size >= 3) {
                val p = android.graphics.Path().apply {
                    moveTo(engine.polyLassoPoints.first().first, engine.polyLassoPoints.first().second)
                    engine.polyLassoPoints.drop(1).forEach { lineTo(it.first, it.second) }
                    close()
                }
                val b = android.graphics.RectF(); p.computeBounds(b, true)
                engine.captureSelection(b, p)
                engine.polyLassoPoints.clear()
                polyActionsRow.visibility = View.GONE
                canvasView.invalidate()
            }
        })
        canvasHost.addView(polyActionsRow, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            setMargins(0, dp(8), 0, 0)
        })

        // Bottom customizable toolbar strip
        toolbarScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        toolbarRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(4), dp(6), dp(6))
        }
        rebuildToolbar()
        toolbarScroll.addView(toolbarRow)

        col.addView(topBar)
        if (paletteAtTop) col.addView(paletteRibbon)
        col.addView(canvasHost)
        if (!paletteAtTop) col.addView(paletteRibbon)
        col.addView(toolbarScroll)

        rootFrame.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Floating movable quick tool & color selector panels
        floatingToolPanel = buildFloatingQuickPanel("TOOLS", isToolPanel = true)
        floatingColorPanel = buildFloatingQuickPanel("COLOR", isToolPanel = false)
        floatingToolPanel.visibility = View.GONE
        floatingColorPanel.visibility = View.GONE
        rootFrame.addView(floatingToolPanel, FrameLayout.LayoutParams(dp(180), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.START
            setMargins(dp(10), dp(72), 0, 0)
        })
        rootFrame.addView(floatingColorPanel, FrameLayout.LayoutParams(dp(210), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.END
            setMargins(0, dp(72), dp(10), 0)
        })

        setContentView(rootFrame)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildFloatingQuickPanel(title: String, isToolPanel: Boolean): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(8))
        }
        val dragHandle = TextView(this).apply {
            text = "$title  (drag)"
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
            val hexInput = EditText(this).apply {
                hint = "#RRGGBB"
                setText(String.format("#%06X", engine.activeColor and 0xFFFFFF))
                textSize = 12f
                typeface = Typeface.MONOSPACE
            }
            val applyBtn = makeSmallPillBtn("Apply Hex") {
                runCatching {
                    val txt = hexInput.text.toString().trim()
                    val parsed = Color.parseColor(if (txt.startsWith("#")) txt else "#$txt")
                    engine.activeColor = parsed
                    if (!lastColorSwatches.contains(parsed)) lastColorSwatches.add(0, parsed)
                    rebuildPaletteRibbon()
                    updateStatus()
                }.onFailure {
                    Toast.makeText(this, "Invalid hex color", Toast.LENGTH_SHORT).show()
                }
            }
            card.addView(hexInput)
            card.addView(applyBtn)
        }
        return card
    }

    private fun rebuildPaletteRibbon() {
        paletteRibbon.removeAllViews()
        val rows = paletteRows.coerceIn(1, 3)
        val perRow = 8
        for (r in 0 until rows) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val start = (r * perRow) % lastColorSwatches.size
            for (c in 0 until perRow) {
                val color = lastColorSwatches[(start + c) % lastColorSwatches.size]
                val sw = View(this).apply {
                    background = makeSwatchDrawable(color, color == engine.activeColor)
                    setOnClickListener {
                        engine.activeColor = color
                        hapticTick()
                        rebuildPaletteRibbon()
                        updateStatus()
                    }
                }
                row.addView(sw, LinearLayout.LayoutParams(0, dp(26), 1f).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) })
            }
            paletteRibbon.addView(row)
        }
    }

    private fun rebuildToolbar() {
        toolbarRow.removeAllViews()
        val entries: List<Triple<SketchIcons.Kind, String, () -> Unit>> = listOf(
            Triple(SketchIcons.Kind.BRUSH, "Brush") { selectTool(SketchEngine.Tool.BRUSH) },
            Triple(SketchIcons.Kind.RECOLOR, "Recolor") { selectTool(SketchEngine.Tool.RECOLOR) },
            Triple(SketchIcons.Kind.ERASER, "Eraser") { selectTool(SketchEngine.Tool.ERASER) },
            Triple(SketchIcons.Kind.OFFSET_BRUSH, "Offset Cursor") { selectTool(SketchEngine.Tool.OFFSET_BRUSH) },
            Triple(SketchIcons.Kind.EYEDROPPER, "Eyedropper") { selectTool(SketchEngine.Tool.EYEDROPPER) },
            Triple(SketchIcons.Kind.PAN, "Pan/Zoom") { selectTool(SketchEngine.Tool.PAN) },
            Triple(SketchIcons.Kind.FILL, "Fill") { selectTool(SketchEngine.Tool.FILL) },
            Triple(SketchIcons.Kind.LASSO_FILL, "Lasso Fill") { selectTool(SketchEngine.Tool.LASSO_FILL) },
            Triple(SketchIcons.Kind.LINE, "Line") { selectTool(SketchEngine.Tool.LINE) },
            Triple(SketchIcons.Kind.ARROW, "Arrow") { selectTool(SketchEngine.Tool.ARROW) },
            Triple(SketchIcons.Kind.SHAPE, "Shape") { selectTool(SketchEngine.Tool.SHAPE) },
            Triple(SketchIcons.Kind.SELECTION, "Select") { selectTool(SketchEngine.Tool.SELECTION) },
            Triple(SketchIcons.Kind.TEXT, "Text") { selectTool(SketchEngine.Tool.TEXT) },
            Triple(SketchIcons.Kind.IMAGE, "Insert Image") { pickFile(REQ_IMPORT_IMAGE, "image/*") },
            Triple(SketchIcons.Kind.BLUR, "Radial Blur") { selectTool(SketchEngine.Tool.BLUR) },
            Triple(SketchIcons.Kind.LIQUIFY, "Liquify") { selectTool(SketchEngine.Tool.LIQUIFY) },
            Triple(SketchIcons.Kind.MOSAIC, "Mosaic") { selectTool(SketchEngine.Tool.MOSAIC) },
            Triple(SketchIcons.Kind.LAYERS, "Layers") { showLayersSheet() },
            Triple(SketchIcons.Kind.PALETTE, "Brush Tips") { showBrushStudioSheet() },
            Triple(SketchIcons.Kind.GRID, "Grid & BG") { showCanvasGridSheet() },
            Triple(SketchIcons.Kind.RESIZE, "Resize") { showResizeSheet() },
            Triple(SketchIcons.Kind.SAVE, "Saves") { showSavesSheet() },
            Triple(SketchIcons.Kind.EXPORT, "Export") { showExportSheet() },
            Triple(SketchIcons.Kind.VIDEO, "Timelapse") { showSpeedpaintSheet() },
            Triple(SketchIcons.Kind.CLEAR, "Clear Layer") {
                engine.clearActiveLayer()
                canvasView.invalidate()
                updateStatus()
            }
        )
        entries.forEach { (kind, desc, action) ->
            val btn = makeIconBtn(kind, desc, action)
            toolbarRow.addView(btn, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(3) })
        }
    }

    private fun selectTool(tool: SketchEngine.Tool) {
        engine.activeTool = tool
        offsetDrawBtn.visibility = if (tool == SketchEngine.Tool.OFFSET_BRUSH) View.VISIBLE else View.GONE
        polyActionsRow.visibility = if (tool == SketchEngine.Tool.SELECTION && engine.selectionMode == SketchEngine.SelectionMode.POLY_LASSO) View.VISIBLE else View.GONE
        hapticTick()
        updateStatus()
    }

    private fun wireCanvasCallbacks() {
        canvasView.onColorPicked = { c ->
            if (!lastColorSwatches.contains(c)) lastColorSwatches.add(0, c)
            rebuildPaletteRibbon()
            updateStatus()
        }
        canvasView.onStatusChanged = { msg -> statusTv.text = msg }
        canvasView.onTwoFingerUndo = { performUndo() }
        canvasView.onHapticTick = { hapticTick() }
        canvasView.onTextTap = { cx, cy -> showTextInsertSheet(cx, cy) }
    }

    private fun performUndo() {
        if (engine.undo()) {
            hapticTick()
            canvasView.invalidate()
            updateStatus()
        }
    }

    private fun performRedo() {
        if (engine.redo()) {
            hapticTick()
            canvasView.invalidate()
            updateStatus()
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
        view.setOnLongClickListener {
            mainHandler.post(run)
            true
        }
        view.setOnTouchListener { _, ev ->
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                mainHandler.removeCallbacks(run)
            }
            false
        }
    }

    private fun toggleBannerMode() {
        canvasView.readOnlyBannerMode = !canvasView.readOnlyBannerMode
        toolbarScroll.visibility = if (canvasView.readOnlyBannerMode) View.GONE else View.VISIBLE
        paletteRibbon.visibility = if (canvasView.readOnlyBannerMode) View.GONE else View.VISIBLE
        updateStatus()
        Toast.makeText(this, if (canvasView.readOnlyBannerMode) "Banner mode ON (Vol Up+Down = Menu)" else "Banner mode OFF", Toast.LENGTH_SHORT).show()
    }

    private fun updateStatus() {
        val zoomPct = (engine.currentZoom() * 100f).toInt()
        val ramMb = SketchMemoryBudget.formatBytes(memoryManager.snapshot().trackedRamBytes)
        val tag = if (canvasView.readOnlyBannerMode) "BANNER" else engine.activeTool.name
        statusTv.text = "$tag · ${engine.canvasWidth}x${engine.canvasHeight} · ${zoomPct}% · $ramMb"
    }

    private fun applyTheme() {
        val bg = Color.parseColor(if (isDarkTheme) "#000000" else "#F8FAFC")
        val bar = Color.parseColor(if (isDarkTheme) "#0E0E12" else "#FFFFFF")
        val border = Color.parseColor(if (isDarkTheme) "#1E1E26" else "#E2E8F0")
        val fg = Color.parseColor(if (isDarkTheme) "#F8FAFC" else "#0F172A")
        val muted = Color.parseColor(if (isDarkTheme) "#94A3B8" else "#475569")

        rootFrame.setBackgroundColor(bg)
        topBar.setBackgroundColor(bar)
        toolbarScroll.setBackgroundColor(bar)
        paletteRibbon.setBackgroundColor(bar)
        statusTv.setTextColor(muted)
        floatingToolPanel.background = makeRoundedBg(bar, border, 12f)
        floatingColorPanel.background = makeRoundedBg(bar, border, 12f)
        offsetDrawBtn.background = makeRoundedBg(Color.parseColor("#0284C7"), Color.parseColor("#38BDF8"), 14f)
        offsetDrawBtn.setTextColor(Color.WHITE)
        canvasView.isDarkTheme = isDarkTheme
        for (i in 0 until topBar.childCount) {
            val v = topBar.getChildAt(i)
            if (v is LinearLayout && v.childCount > 0 && v.getChildAt(0) is TextView) {
                (v.getChildAt(0) as TextView).setTextColor(fg)
            }
        }
        canvasView.invalidate()
    }

    private fun applyWindowOptions() {
        if (keepScreenOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val lp = window.attributes
        lp.screenBrightness = if (maxBrightness) 1.0f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = lp
    }

    private fun applyAppLockWindowSecurity() {
        val secure = runCatching { AppLockManager.getInstance(this).isScreenshotProtectionRequired() }.getOrDefault(false)
        if (secure) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    // ---- Modal Sheets (zero AlertDialog.Builder) ----

    private fun showSheet(title: String, buildBody: (LinearLayout, Dialog) -> Unit) {
        val d = Dialog(this)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        d.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        val secure = runCatching { AppLockManager.getInstance(this).isScreenshotProtectionRequired() }.getOrDefault(false)
        if (secure) d.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)

        val bg = Color.parseColor(if (isDarkTheme) "#0E0E12" else "#FFFFFF")
        val stroke = Color.parseColor(if (isDarkTheme) "#1E1E26" else "#E2E8F0")
        val fg = Color.parseColor(if (isDarkTheme) "#F8FAFC" else "#0F172A")

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = makeRoundedBg(bg, stroke, 16f)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = title
            textSize = 15.5f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(fg)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(makeIconBtn(SketchIcons.Kind.CLOSE, "Close") { d.dismiss() })
        card.addView(header)

        val scroll = ScrollView(this)
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(body)
        buildBody(body, d)
        card.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        d.setContentView(card)
        d.setOnDismissListener { activeDialogs.remove(d) }
        d.window?.setLayout((resources.displayMetrics.widthPixels * 0.94f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        activeDialogs.add(d)
        d.show()
    }

    private fun showRamModal() {
        showSheet("RAM Breakdown") { body, d ->
            val tv = TextView(this).apply {
                text = memoryManager.buildReportText()
                typeface = Typeface.MONOSPACE
                fontFeatureSettings = "tnum"
                textSize = 11.5f
                setTextColor(Color.parseColor(if (isDarkTheme) "#CBD5E1" else "#334155"))
                setPadding(0, dp(6), 0, dp(10))
            }
            body.addView(tv)
            body.addView(makeFullBtn("Release Caches & Spill Undo") {
                memoryManager.releaseCaches()
                tv.text = memoryManager.buildReportText()
                updateStatus()
            })
            body.addView(makeFullBtn("Done") { d.dismiss() })
        }
    }

    private fun showBrushStudioSheet() {
        showSheet("Brush Tip Studio (${engine.customTips.size} custom)") { body, d ->
            val preview = ImageView(this).apply {
                minimumHeight = dp(76)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            val loadTv = TextView(this).apply {
                typeface = Typeface.MONOSPACE
                textSize = 11f
            }
            fun refreshPreview() {
                val est = SketchBrushEngine.estimateStrokeCost(engine.activeTip, engine.brushSizePx, 280f)
                loadTv.text = "Est: ${String.format(Locale.US, "%.1f", est.estimatedMs)} ms (${est.stampCount} stamps)${if (est.highLoadWarning) " · HIGH LOAD" else ""}"
                loadTv.setTextColor(Color.parseColor(if (est.highLoadWarning) "#F59E0B" else "#22C55E"))
                val bmp = Bitmap.createBitmap(420, 96, Bitmap.Config.ARGB_8888)
                val c = Canvas(bmp)
                val paint = Paint(if (engine.pixelArtMode && !engine.pixelArtAntiAlias) 0 else Paint.ANTI_ALIAS_FLAG).apply { color = engine.activeColor }
                val samples = SketchBrushEngine.generateSegmentStamps(engine.activeTip, 28f, 48f, 392f, 48f, engine.brushSizePx.coerceIn(6f, 44f), engine.brushOpacityPct / 100f, 0.85f, 0.3f, 0.5f, 7, true)
                samples.forEach { s ->
                    paint.alpha = (s.opacity01 * 255f).toInt().coerceIn(8, 255)
                    c.drawCircle(s.x, s.y, s.diameter / 2f, paint)
                }
                preview.setImageBitmap(bmp)
            }
            body.addView(preview)
            body.addView(loadTv)
            refreshPreview()

            body.addView(makeSectionLabel("16 Preset Tips"))
            val allTips = SketchBrushEngine.PRESET_TIPS + engine.customTips
            allTips.forEach { tip ->
                body.addView(makeFullBtn("${tip.name} (${tip.shape.name} · ${tip.blendMode.name})") {
                    engine.activeTip = tip
                    refreshPreview()
                })
            }
            body.addView(makeFullBtn("Toggle Pixel-Art Mode (${if (engine.pixelArtMode) "ON" else "OFF"})") {
                engine.pixelArtMode = !engine.pixelArtMode
                refreshPreview()
                canvasView.invalidate()
            })
            body.addView(makeFullBtn("Import .txt Tip (max 4 MiB)") { d.dismiss(); pickFile(REQ_IMPORT_TIP, "text/*") })
            body.addView(makeFullBtn("Export Active Tip (.txt)") { d.dismiss(); createFile(REQ_EXPORT_TIP, "text/plain", "${engine.activeTip.id}.txt") })
        }
    }

    private fun showLayersSheet() {
        showSheet("Layers (${engine.layers.size}/16)") { body, d ->
            body.addView(makeFullBtn("+ Add Blank Layer") {
                if (!engine.addLayer()) Toast.makeText(this, "RAM limit or max layers reached", Toast.LENGTH_SHORT).show()
                d.dismiss(); showLayersSheet(); canvasView.invalidate()
            })
            engine.layers.indices.reversed().forEach { idx ->
                val layer = engine.layers[idx]
                val activeMark = if (idx == engine.activeLayerIndex) "[ACTIVE] " else ""
                val visMark = if (layer.visible) "ON" else "OFF"
                body.addView(makeSectionLabel("$activeMark${layer.name} · $visMark · ${layer.opacity * 100 / 255}%"))
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                row.addView(makeSmallPillBtn("Use") { engine.selectLayer(idx); d.dismiss(); showLayersSheet() })
                row.addView(makeSmallPillBtn("Eye") { engine.toggleLayerVisibility(idx); canvasView.invalidate(); d.dismiss(); showLayersSheet() })
                row.addView(makeSmallPillBtn("Dup") { engine.duplicateLayer(idx); d.dismiss(); showLayersSheet() })
                row.addView(makeSmallPillBtn("Merge") { engine.mergeDown(idx); canvasView.invalidate(); d.dismiss(); showLayersSheet() })
                row.addView(makeSmallPillBtn("Del") { engine.deleteLayer(idx); canvasView.invalidate(); d.dismiss(); showLayersSheet() })
                body.addView(row)

                val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                row2.addView(makeSmallPillBtn("Up") { engine.moveLayer(idx, 1); canvasView.invalidate(); d.dismiss(); showLayersSheet() })
                row2.addView(makeSmallPillBtn("Down") { engine.moveLayer(idx, -1); canvasView.invalidate(); d.dismiss(); showLayersSheet() })
                row2.addView(makeSmallPillBtn("Flip H") { engine.flipLayer(idx, true); canvasView.invalidate() })
                row2.addView(makeSmallPillBtn("Flip V") { engine.flipLayer(idx, false); canvasView.invalidate() })
                row2.addView(makeSmallPillBtn("Invert") { engine.applyLayerColorFilter(idx, invert = true); canvasView.invalidate() })
                body.addView(row2)

                val opSeek = SeekBar(this).apply {
                    max = 255; progress = layer.opacity
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                            if (fromUser) { engine.setLayerOpacity(idx, p); canvasView.invalidate() }
                        }
                        override fun onStartTrackingTouch(sb: SeekBar?) {}
                        override fun onStopTrackingTouch(sb: SeekBar?) {}
                    })
                }
                body.addView(opSeek)
            }
        }
    }

    private fun showCanvasGridSheet() {
        showSheet("Grid, Background & Modes") { body, d ->
            body.addView(makeSectionLabel("Grid Overlay"))
            SketchEngine.GridMode.values().forEach { mode ->
                body.addView(makeFullBtn("${if (engine.gridMode == mode) "✓ " else ""}${mode.name}") {
                    engine.gridMode = mode; canvasView.invalidate(); d.dismiss()
                })
            }
            body.addView(makeSectionLabel("Line / Arrow / Shape Style"))
            body.addView(makeFullBtn("Line: ${engine.lineStyle.name} (tap to cycle)") {
                val vals = SketchEngine.LineStyle.values()
                engine.lineStyle = vals[(engine.lineStyle.ordinal + 1) % vals.size]
                d.dismiss(); showCanvasGridSheet()
            })
            body.addView(makeFullBtn("Arrow: ${engine.arrowStyle.name} · Rev=${engine.arrowReverse}") {
                val vals = SketchEngine.ArrowStyle.values()
                engine.arrowStyle = vals[(engine.arrowStyle.ordinal + 1) % vals.size]
                d.dismiss(); showCanvasGridSheet()
            })
            body.addView(makeFullBtn("Shape: ${engine.shapeKind.name} · Fill=${engine.shapeFilled}") {
                val vals = SketchEngine.ShapeKind.values()
                engine.shapeKind = vals[(engine.shapeKind.ordinal + 1) % vals.size]
                engine.shapeFilled = !engine.shapeFilled
                d.dismiss(); showCanvasGridSheet()
            })
            body.addView(makeFullBtn("Selection: ${engine.selectionMode.name}") {
                val vals = SketchEngine.SelectionMode.values()
                engine.selectionMode = vals[(engine.selectionMode.ordinal + 1) % vals.size]
                polyActionsRow.visibility = if (engine.activeTool == SketchEngine.Tool.SELECTION && engine.selectionMode == SketchEngine.SelectionMode.POLY_LASSO) View.VISIBLE else View.GONE
                d.dismiss(); showCanvasGridSheet()
            })
            if (engine.selection != null) {
                body.addView(makeFullBtn("Selection: Copy / Flip H / Remove BG / Binarize / Commit") {
                    engine.commitSelection(); canvasView.invalidate(); d.dismiss()
                })
                body.addView(makeFullBtn("Remove Selection Background") { engine.removeSelectionBackground(); canvasView.invalidate() })
                body.addView(makeFullBtn("Binarize Selection") { engine.binarizeSelection(); canvasView.invalidate() })
                body.addView(makeFullBtn("Flip Selection Horizontal") { engine.flipSelection(true); canvasView.invalidate() })
                body.addView(makeFullBtn("Duplicate Selection") { engine.copySelectionInPlace(); canvasView.invalidate() })
            }
            body.addView(makeFullBtn("Toggle Transparent Background") {
                engine.backgroundOpacity = if (engine.backgroundOpacity > 0) 0 else 255
                canvasView.invalidate()
            })
            body.addView(makeFullBtn("Cycle Checkerboard Size (${engine.checkerboardSizePx} px)") {
                engine.checkerboardSizePx = when (engine.checkerboardSizePx) { 12 -> 24; 24 -> 40; else -> 12 }
                canvasView.invalidate(); d.dismiss(); showCanvasGridSheet()
            })
        }
    }

    private fun showResizeSheet() {
        showSheet("Canvas Resize (min 8x8 px)") { body, d ->
            val wEt = EditText(this).apply { setText(engine.canvasWidth.toString()); hint = "Width px" }
            val hEt = EditText(this).apply { setText(engine.canvasHeight.toString()); hint = "Height px" }
            val lockAspectCb = CheckBox(this).apply { text = "Lock aspect ratio"; isChecked = true }
            val scaleCb = CheckBox(this).apply { text = "Scale artwork"; isChecked = false }
            val smoothCb = CheckBox(this).apply { text = "Smoothing (anti-alias)"; isChecked = true }
            val summaryTv = TextView(this).apply { typeface = Typeface.MONOSPACE; textSize = 11f }
            var anchor = SketchBrushEngine.Anchor.CENTER

            fun refreshSummary() {
                val rw = wEt.text.toString().toIntOrNull() ?: engine.canvasWidth
                val rh = hEt.text.toString().toIntOrNull() ?: engine.canvasHeight
                summaryTv.text = SketchBrushEngine.computeResizePlacement(engine.canvasWidth, engine.canvasHeight, rw, rh, anchor, lockAspectCb.isChecked, scaleCb.isChecked).summary
            }
            body.addView(wEt); body.addView(hEt)
            body.addView(lockAspectCb); body.addView(scaleCb); body.addView(smoothCb)
            body.addView(summaryTv)
            refreshSummary()
            body.addView(makeFullBtn("Apply Resize") {
                val rw = wEt.text.toString().toIntOrNull() ?: engine.canvasWidth
                val rh = hEt.text.toString().toIntOrNull() ?: engine.canvasHeight
                val res = engine.resizeCanvas(rw, rh, anchor, lockAspectCb.isChecked, scaleCb.isChecked, smoothCb.isChecked)
                canvasView.resetView(false)
                updateStatus()
                Toast.makeText(this, res.summary, Toast.LENGTH_SHORT).show()
                d.dismiss()
            })
        }
    }

    private fun showTextInsertSheet(cx: Float, cy: Float) {
        showSheet("Insert Text") { body, d ->
            val et = EditText(this).apply { setText(engine.lastText); hint = "Enter text" }
            val outlineCb = CheckBox(this).apply { text = "Text outline"; isChecked = engine.textOutline }
            body.addView(et)
            body.addView(outlineCb)
            body.addView(makeFullBtn("Place on Canvas") {
                engine.textOutline = outlineCb.isChecked
                engine.drawTextAt(et.text.toString(), cx, cy)
                canvasView.invalidate()
                d.dismiss()
            })
            body.addView(makeFullBtn("Import Custom Font (.ttf / .otf / .zip)") { d.dismiss(); pickFile(REQ_IMPORT_FONT, "*/*") })
        }
    }

    private fun showSavesSheet() {
        showSheet("Internal Saves & Autosaves") { body, d ->
            val nameEt = EditText(this).apply { setText(activeProjectName); hint = "Project name" }
            val histCb = CheckBox(this).apply { text = "Persist undo history"; isChecked = false }
            body.addView(nameEt); body.addView(histCb)
            body.addView(makeFullBtn("Save Project (up to 3 versions)") {
                val n = nameEt.text.toString().trim().ifBlank { "Untitled Sketch" }
                worker.execute {
                    val saved = SketchStorage.saveProject(this, activeProjectId, n, engine, histCb.isChecked)
                    mainHandler.post {
                        if (saved != null) { activeProjectId = saved.id; activeProjectName = saved.name }
                        Toast.makeText(this, if (saved != null) "Saved $n" else "Save failed", Toast.LENGTH_SHORT).show()
                        d.dismiss()
                    }
                }
            })
            val list = SketchStorage.listProjects(this, includeAutosaves = true)
            if (list.isEmpty()) body.addView(makeSectionLabel("No saved projects yet"))
            list.forEach { m ->
                val badge = buildString {
                    if (m.favorite) append("★ ")
                    if (m.isAutosave) append("[AUTO] ")
                    append(m.name)
                }
                body.addView(makeSectionLabel("$badge · ${m.width}x${m.height} · v${m.versionCount} · ${SketchMemoryBudget.formatBytes(m.sizeBytes)}"))
                val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                r.addView(makeSmallPillBtn("Open") {
                    worker.execute {
                        val loaded = SketchStorage.loadProject(this, m.id, 1, m.isAutosave)
                        if (loaded != null) {
                            mainHandler.post {
                                engine.loadProjectBundle(loaded.first, loaded.second)
                                activeProjectId = m.id; activeProjectName = m.name
                                canvasView.resetView(false); updateStatus(); d.dismiss()
                            }
                        }
                    }
                })
                if (!m.isAutosave) {
                    r.addView(makeSmallPillBtn("Fav") { SketchStorage.toggleFavorite(this, m.id); d.dismiss(); showSavesSheet() })
                    r.addView(makeSmallPillBtn("Dup") { SketchStorage.duplicateProject(this, m.id); d.dismiss(); showSavesSheet() })
                    r.addView(makeSmallPillBtn("ClrHist") { SketchStorage.clearProjectHistory(this, m.id); d.dismiss(); showSavesSheet() })
                }
                r.addView(makeSmallPillBtn("Del") { SketchStorage.deleteProject(this, m.id, m.isAutosave); d.dismiss(); showSavesSheet() })
                body.addView(r)
            }
        }
    }

    private fun showExportSheet() {
        showSheet("Export & Interop") { body, d ->
            body.addView(makeFullBtn("Export PNG to Gallery (MediaStore)") {
                exportGallery(asJpeg = false); d.dismiss()
            })
            body.addView(makeFullBtn("Export JPEG to Gallery (MediaStore)") {
                exportGallery(asJpeg = true); d.dismiss()
            })
            body.addView(makeFullBtn("Export Single-Page PDF") {
                d.dismiss(); createFile(REQ_EXPORT_PDF, "application/pdf", "${activeProjectName}.pdf")
            })
            body.addView(makeFullBtn("Export OpenRaster (.ora)") {
                d.dismiss(); createFile(REQ_EXPORT_ORA, "application/octet-stream", "${activeProjectName}.ora")
            })
            body.addView(makeFullBtn("Import OpenRaster (.ora)") {
                d.dismiss(); pickFile(REQ_IMPORT_ORA, "*/*")
            })
            body.addView(makeFullBtn("Export Project ZIP") {
                d.dismiss(); createFile(REQ_EXPORT_ZIP, "application/zip", "${activeProjectName}.zip")
            })
            body.addView(makeFullBtn("Export Batch All Projects ZIP") {
                d.dismiss(); createFile(REQ_EXPORT_BATCH_ZIP, "application/zip", "ferrite_sketches_batch.zip")
            })
            body.addView(makeFullBtn("Import Project ZIP") {
                d.dismiss(); pickFile(REQ_IMPORT_ZIP, "application/zip")
            })
            if (BuildConfig.FLAVOR == "full") {
                body.addView(makeFullBtn("Share / Send to Chat (full flavor)") {
                    d.dismiss(); shareToFerriteChat()
                })
            }
        }
    }

    private fun showSpeedpaintSheet() {
        showSheet("Speedpaint Timelapse (.mp4)") { body, d ->
            val count = engine.getSpeedpaintFrameCount()
            val status = TextView(this).apply {
                text = "Recorded snapshots: $count (EGL14 + GLES20 -> MediaCodec -> MediaMuxer)"
                typeface = Typeface.MONOSPACE
                textSize = 11f
            }
            val videoView = VideoView(this).apply { visibility = View.GONE }
            body.addView(status)
            body.addView(videoView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(220)))
            body.addView(makeFullBtn("Generate & Preview .mp4") {
                if (count < 2) {
                    Toast.makeText(this, "Draw at least 2 strokes first", Toast.LENGTH_SHORT).show()
                    return@makeFullBtn
                }
                val cancel = AtomicBoolean(false)
                exportSpeedpaintCancel = cancel
                val outFile = File(cacheDir, "ferrite_timelapse.mp4")
                worker.execute {
                    val ok = SketchStorage.exportSpeedpaintMp4(
                        framesProvider = { idx -> engine.decodeSpeedpaintFrame(idx) },
                        frameCount = count,
                        outFile = outFile,
                        width = engine.canvasWidth,
                        height = engine.canvasHeight,
                        fps = 12,
                        cancelFlag = cancel
                    ) { cur, tot ->
                        mainHandler.post { status.text = "Encoding $cur / $tot..." }
                    }
                    mainHandler.post {
                        if (ok && outFile.exists()) {
                            status.text = "Ready: ${SketchMemoryBudget.formatBytes(outFile.length())}"
                            videoView.visibility = View.VISIBLE
                            videoView.setVideoPath(outFile.absolutePath)
                            videoView.start()
                        } else {
                            status.text = if (cancel.get()) "Canceled" else "Encoding failed on this device"
                        }
                    }
                }
            })
            body.addView(makeFullBtn("Cancel Encoding") { exportSpeedpaintCancel?.set(true) })
        }
    }

    private fun showMainMenuSheet() {
        showSheet("Sketch Settings & Controls") { body, d ->
            body.addView(makeFullBtn("Floating Tool Panel (${if (floatingToolPanel.visibility == View.VISIBLE) "ON" else "OFF"})") {
                floatingToolPanel.visibility = if (floatingToolPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE; d.dismiss()
            })
            body.addView(makeFullBtn("Floating Color Panel (${if (floatingColorPanel.visibility == View.VISIBLE) "ON" else "OFF"})") {
                floatingColorPanel.visibility = if (floatingColorPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE; d.dismiss()
            })
            body.addView(makeFullBtn("Reset View 1:1") { canvasView.resetView(oneToOne = true); updateStatus(); d.dismiss() })
            body.addView(makeFullBtn("Fit Canvas") { canvasView.resetView(oneToOne = false); updateStatus(); d.dismiss() })
            body.addView(makeFullBtn("Rotation Lock: ${if (engine.rotationLocked) "ON" else "OFF"}") {
                engine.rotationLocked = !engine.rotationLocked; d.dismiss()
            })
            body.addView(makeFullBtn("Stylus-Only Mode: ${if (canvasView.stylusOnlyMode) "ON" else "OFF"}") {
                canvasView.stylusOnlyMode = !canvasView.stylusOnlyMode; d.dismiss()
            })
            body.addView(makeFullBtn("Reset Pressure Calibration") { canvasView.pressureGain = 1.0f; Toast.makeText(this, "Pressure gain reset to 1.0x", Toast.LENGTH_SHORT).show() })
            body.addView(makeFullBtn("Palette Ribbon: ${paletteRows} row(s) (${if (paletteAtTop) "Top" else "Bottom"})") {
                paletteRows = if (paletteRows == 1) 3 else 1; rebuildPaletteRibbon(); saveSketchPrefs(); d.dismiss()
            })
            body.addView(makeFullBtn("Button Shape: ${buttonShape.name}") {
                val vals = ButtonShape.values()
                buttonShape = vals[(buttonShape.ordinal + 1) % vals.size]
                rebuildToolbar(); saveSketchPrefs(); d.dismiss()
            })
            body.addView(makeFullBtn("Hardware Acceleration: ${if (hwAccelEnabled) "ON" else "OFF"}") {
                hwAccelEnabled = !hwAccelEnabled; canvasView.setHardwareAccelerationEnabled(hwAccelEnabled); saveSketchPrefs(); d.dismiss()
            })
            body.addView(makeFullBtn("2-Finger Tap Undo: ${if (canvasView.twoFingerTapUndoEnabled) "ON" else "OFF"}") {
                canvasView.twoFingerTapUndoEnabled = !canvasView.twoFingerTapUndoEnabled; d.dismiss()
            })
            body.addView(makeFullBtn("Back-Key Undo: ${if (backKeyUndo) "ON" else "OFF"}") {
                backKeyUndo = !backKeyUndo; saveSketchPrefs(); d.dismiss()
            })
            body.addView(makeFullBtn("E-Ink Flash Clear") { canvasView.triggerEinkFlash(); d.dismiss() })
            body.addView(makeFullBtn("Keep Screen On: ${if (keepScreenOn) "ON" else "OFF"}") {
                keepScreenOn = !keepScreenOn; applyWindowOptions(); saveSketchPrefs(); d.dismiss()
            })
            body.addView(makeFullBtn("Max Brightness: ${if (maxBrightness) "ON" else "OFF"}") {
                maxBrightness = !maxBrightness; applyWindowOptions(); saveSketchPrefs(); d.dismiss()
            })
            body.addView(makeFullBtn("Lock Orientation Toggle") {
                requestedOrientation = if (requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_LOCKED) {
                    ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                } else ActivityInfo.SCREEN_ORIENTATION_LOCKED
                d.dismiss()
            })
            body.addView(makeFullBtn("Quick Gesture Guide") {
                d.dismiss()
                showSheet("Quick Gestures") { gb, _ ->
                    gb.addView(makeSectionLabel("1 finger / stylus: Draw active tool\n2 fingers drag/pinch: Pan, zoom & rotate\n2 fingers quick tap: Undo\nHold on canvas: Eyedropper sample\nHold Undo/Redo: Multi-step repeat\nVol Up+Down together: Open menu (Banner mode)"))
                }
            })
            body.addView(makeFullBtn("Export Settings (.txt)") { d.dismiss(); createFile(REQ_EXPORT_SETTINGS, "text/plain", "ferrite_sketch_settings.txt") })
            body.addView(makeFullBtn("Import Settings (.txt)") { d.dismiss(); pickFile(REQ_IMPORT_SETTINGS, "text/*") })
        }
    }

    private fun exportGallery(asJpeg: Boolean) {
        worker.execute {
            val flat = engine.renderFlattenedWithBackground()
            val outBmp = if (engine.pixelArtMode) {
                val (pw, ph) = SketchBrushEngine.computePixelArtExportSize(flat.width, flat.height, 4)
                Bitmap.createScaledBitmap(flat, pw, ph, false).also { if (it !== flat) flat.recycle() }
            } else flat
            val uri = SketchStorage.exportMediaStoreImage(this, outBmp, activeProjectName, asJpeg)
            if (!outBmp.isRecycled) outBmp.recycle()
            mainHandler.post {
                Toast.makeText(this, if (uri != null) "Saved to Pictures/FerriteSketch" else "Export failed", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun shareToFerriteChat() {
        worker.execute {
            val flat = engine.renderFlattenedWithBackground()
            val uri = SketchStorage.exportMediaStoreImage(this, flat, activeProjectName, false)
            if (!flat.isRecycled) flat.recycle()
            mainHandler.post {
                if (uri != null) {
                    val share = Intent(Intent.ACTION_SEND).apply {
                        type = "image/png"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(share, "Share Sketch"))
                }
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (volumeShortcuts) {
            if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                volUpDown = true
                if (volDownDown) { showMainMenuSheet(); return true }
                if (!canvasView.readOnlyBannerMode) { performUndo(); return true }
            }
            if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
                volDownDown = true
                if (volUpDown) { showMainMenuSheet(); return true }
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
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = mime
        }
        startActivityForResult(i, reqCode)
    }

    private fun createFile(reqCode: Int, mime: String, defaultName: String) {
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = mime
            putExtra(Intent.EXTRA_TITLE, defaultName)
        }
        startActivityForResult(i, reqCode)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != Activity.RESULT_OK) return
        val uri = data?.data ?: return
        worker.execute {
            when (requestCode) {
                REQ_IMPORT_IMAGE -> {
                    val ok = engine.insertImageFromUri(this, uri, cropToFill = false, roundedCorners = false, removeBg = false)
                    mainHandler.post { canvasView.invalidate(); toastResult(ok, "Image inserted", "Image failed") }
                }
                REQ_IMPORT_ZIP -> {
                    val bundle = contentResolver.openInputStream(uri)?.use { SketchStorage.readBundleZip(it) }
                    mainHandler.post {
                        if (bundle != null) { engine.loadProjectBundle(bundle); canvasView.resetView(false); updateStatus(); }
                        toastResult(bundle != null, "Imported ZIP", "Invalid ZIP")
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
                        toastResult(tip != null, "Tip imported", "Invalid or >4 MiB tip")
                    }
                }
                REQ_IMPORT_SETTINGS -> {
                    val raw = contentResolver.openInputStream(uri)?.use { it.bufferedReader().readText() }
                    val map = raw?.let { SketchStorage.parseSettingsTxt(it) } ?: emptyMap()
                    mainHandler.post {
                        applySettingsMap(map)
                        toastResult(map.isNotEmpty(), "Settings imported", "No settings found")
                    }
                }
                REQ_EXPORT_ZIP -> {
                    val ok = runCatching {
                        contentResolver.openOutputStream(uri)?.use { out ->
                            SketchStorage.writeBundleZip(engine.exportProjectBundle(activeProjectId ?: "exp", activeProjectName), out)
                        } != null
                    }.getOrDefault(false)
                    mainHandler.post { toastResult(ok, "Exported ZIP", "Export failed") }
                }
                REQ_EXPORT_BATCH_ZIP -> {
                    val n = runCatching { contentResolver.openOutputStream(uri)?.use { SketchStorage.exportBatchZip(this, it) } ?: 0 }.getOrDefault(0)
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
                    mainHandler.post { toastResult(ok, "Tip exported", "Export failed") }
                }
                REQ_EXPORT_SETTINGS -> {
                    val ok = runCatching {
                        contentResolver.openOutputStream(uri)?.use { it.write(SketchStorage.exportSettingsTxt(snapshotSettingsMap()).toByteArray(Charsets.UTF_8)) } != null
                    }.getOrDefault(false)
                    mainHandler.post { toastResult(ok, "Settings exported", "Export failed") }
                }
            }
        }
    }

    private fun toastResult(ok: Boolean, okMsg: String, failMsg: String) {
        Toast.makeText(this, if (ok) okMsg else failMsg, Toast.LENGTH_SHORT).show()
    }

    private fun snapshotSettingsMap(): Map<String, String> = mapOf(
        "buttonShape" to buttonShape.name,
        "hwAccelEnabled" to hwAccelEnabled.toString(),
        "keepScreenOn" to keepScreenOn.toString(),
        "maxBrightness" to maxBrightness.toString(),
        "backKeyUndo" to backKeyUndo.toString(),
        "paletteRows" to paletteRows.toString(),
        "paletteAtTop" to paletteAtTop.toString(),
        "autosaveCount" to autosaveCount.toString(),
        "autoOpenLast" to autoOpenLast.toString(),
        "rotationLocked" to engine.rotationLocked.toString()
    )

    private fun applySettingsMap(map: Map<String, String>) {
        map["buttonShape"]?.let { runCatching { buttonShape = ButtonShape.valueOf(it) } }
        map["hwAccelEnabled"]?.toBooleanStrictOrNull()?.let { hwAccelEnabled = it; canvasView.setHardwareAccelerationEnabled(it) }
        map["keepScreenOn"]?.toBooleanStrictOrNull()?.let { keepScreenOn = it }
        map["maxBrightness"]?.toBooleanStrictOrNull()?.let { maxBrightness = it }
        map["backKeyUndo"]?.toBooleanStrictOrNull()?.let { backKeyUndo = it }
        map["paletteRows"]?.toIntOrNull()?.let { paletteRows = it.coerceIn(1, 3) }
        map["paletteAtTop"]?.toBooleanStrictOrNull()?.let { paletteAtTop = it }
        map["autosaveCount"]?.toIntOrNull()?.let { autosaveCount = it.coerceIn(1, 20) }
        map["autoOpenLast"]?.toBooleanStrictOrNull()?.let { autoOpenLast = it }
        map["rotationLocked"]?.toBooleanStrictOrNull()?.let { engine.rotationLocked = it }
        applyWindowOptions(); rebuildPaletteRibbon(); rebuildToolbar(); saveSketchPrefs()
    }

    private fun loadSketchPrefs() {
        val p = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        buttonShape = runCatching { ButtonShape.valueOf(p.getString("btn_shape", ButtonShape.SQUIRCLE.name)!!) }.getOrDefault(ButtonShape.SQUIRCLE)
        hwAccelEnabled = p.getBoolean("hw_accel", true)
        keepScreenOn = p.getBoolean("keep_on", false)
        maxBrightness = p.getBoolean("max_bright", false)
        backKeyUndo = p.getBoolean("back_undo", false)
        paletteRows = p.getInt("palette_rows", 1).coerceIn(1, 3)
        paletteAtTop = p.getBoolean("palette_top", false)
        autosaveCount = p.getInt("autosave_count", 6).coerceIn(1, 20)
        autoOpenLast = p.getBoolean("auto_open_last", false)
    }

    private fun saveSketchPrefs() {
        getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("btn_shape", buttonShape.name)
            .putBoolean("hw_accel", hwAccelEnabled)
            .putBoolean("keep_on", keepScreenOn)
            .putBoolean("max_bright", maxBrightness)
            .putBoolean("back_undo", backKeyUndo)
            .putInt("palette_rows", paletteRows)
            .putBoolean("palette_top", paletteAtTop)
            .putInt("autosave_count", autosaveCount)
            .putBoolean("auto_open_last", autoOpenLast)
            .apply()
    }

    private fun hapticTick() {
        if (hapticsEnabled) rootFrame.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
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
            val r = when (buttonShape) {
                ButtonShape.CIRCLE -> 24f
                ButtonShape.SQUARE -> 4f
                ButtonShape.SQUIRCLE -> 11f
            }
            background = makeRoundedBg(bg, stroke, r)
            setImageDrawable(SketchIcons.create(kind, tint))
            setOnClickListener { onClick() }
        }

    private fun makeFullBtn(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 12.5f
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setPadding(dp(12), dp(8), dp(12), dp(8))
        setTextColor(Color.parseColor(if (isDarkTheme) "#F8FAFC" else "#0F172A"))
        background = makeRoundedBg(
            Color.parseColor(if (isDarkTheme) "#16161D" else "#F1F5F9"),
            Color.parseColor(if (isDarkTheme) "#262D40" else "#CBD5E1"),
            10f
        )
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(0, dp(3), 0, dp(3))
        }
        setOnClickListener { onClick() }
    }

    private fun makeSmallPillBtn(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 10.5f
        minHeight = dp(38)
        setPadding(dp(8), dp(4), dp(8), dp(4))
        setTextColor(Color.parseColor(if (isDarkTheme) "#F8FAFC" else "#0F172A"))
        background = makeRoundedBg(
            Color.parseColor(if (isDarkTheme) "#1C2434" else "#E2E8F0"),
            Color.parseColor(if (isDarkTheme) "#334155" else "#CBD5E1"),
            8f
        )
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(0, dp(2), dp(4), dp(2))
        }
        setOnClickListener { onClick() }
    }

    private fun makeSectionLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 11.5f
        typeface = Typeface.MONOSPACE
        setTextColor(Color.parseColor(if (isDarkTheme) "#94A3B8" else "#475569"))
        setPadding(0, dp(8), 0, dp(3))
    }

    private fun makeRoundedBg(fillColor: Int, strokeColor: Int, radiusDp: Float): GradientDrawable =
        GradientDrawable().apply {
            setColor(fillColor)
            setStroke(dp(1).coerceAtLeast(1), strokeColor)
            cornerRadius = radiusDp * resources.displayMetrics.density
        }

    private fun makeSwatchDrawable(color: Int, selected: Boolean): GradientDrawable =
        GradientDrawable().apply {
            setColor(if (Color.alpha(color) == 0) Color.TRANSPARENT else color)
            setStroke(dp(if (selected) 2 else 1), if (selected) Color.parseColor("#38BDF8") else Color.parseColor("#475569"))
            cornerRadius = 6f * resources.displayMetrics.density
        }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onPause() {
        super.onPause()
        // Lightweight autosave on pause only if canvas has edits
        if (engine.undoStore.canUndo()) {
            val snapshotName = activeProjectName
            val pid = activeProjectId ?: "auto_last"
            worker.execute {
                SketchStorage.saveProject(this, pid, snapshotName, engine, saveHistory = false, isAutosave = true, maxAutosaves = autosaveCount)
            }
        }
        engine.releaseCachesForBackground()
    }

    override fun onStop() {
        super.onStop()
        if (!isFinishing) clearReturnToken()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_BACKGROUND || level >= TRIM_MEMORY_RUNNING_LOW) {
            memoryManager.releaseCaches()
        }
    }

    override fun onDestroy() {
        exportSpeedpaintCancel?.set(true)
        pendingHoldUndoRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingHoldRedoRunnable?.let { mainHandler.removeCallbacks(it) }
        activeDialogs.toList().forEach { runCatching { it.dismiss() } }
        activeDialogs.clear()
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
