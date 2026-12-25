package com.example.floatingvolume.sketch

import com.example.floatingvolume.AppLockManager
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView

/**
 * Full Studio Settings modal with:
 * - Sticky live S-curve brush preview header over checkerboard
 * - Drawing, Background & Canvas, Appearance, Behavior, Device, Pixel-Art Mode & Autosaves (0-20)
 * - Top-right ⋮ menu: Import all settings (.txt), Export all settings (.txt), Reset all settings
 */
object SketchSettingsSheet {

    data class SettingsState(
        var buttonShapeName: String = "SQUIRCLE",
        var checkerBrightness: Int = 50,
        var showStatusBar: Boolean = true,
        var showHelpMessages: Boolean = true,
        var showFloatingToolSelector: Boolean = false,
        var showFloatingColorSelector: Boolean = false,
        var showLayersBtn: Boolean = true,
        var showMenuBtn: Boolean = true,
        var showPaletteRibbon: Boolean = true,
        var showToolStrip: Boolean = true,
        var placeToolStripAtTop: Boolean = false,
        var showNavBar: Boolean = true,
        var paletteRows: Int = 1,
        var paletteAtTop: Boolean = false,
        var twoFingerZoom: Boolean = true,
        var allowCanvasResizeHandles: Boolean = true,
        var allowPanOutsideTransform: Boolean = true,
        var backKeyUndo: Boolean = false,
        var twoFingerTapUndo: Boolean = true,
        var pipetteHoldEnabled: Boolean = true,
        var eyedropperHoldMs: Int = 520,
        var volumeShortcuts: Boolean = true,
        var offsetCursorSpeed: Float = 1.0f,
        var saveProjectHistory: Boolean = false,
        var autoOpenLast: Boolean = false,
        var keepScreenOn: Boolean = false,
        var maxBrightness: Boolean = false,
        var orientationMode: String = "AUTO", // AUTO, PORTRAIT, LANDSCAPE
        var hapticsEnabled: Boolean = true,
        var hwAccelEnabled: Boolean = true,
        var stylusOnlyMode: Boolean = false,
        var toolEdgeAA: Boolean = true,
        var brushSizeScaling: Boolean = false,
        var pixelArtBrushScaling: Boolean = false,
        var ferriteWatermark: Boolean = false,
        var newCanvasPreset: String = "AUTO", // AUTO, AUTO_REDUCED, MANUAL
        var autosaveCount: Int = 6,
        var safMirrorTreeUri: String = ""
    )

    fun show(
        context: Context,
        engine: SketchEngine,
        state: SettingsState,
        isDarkTheme: Boolean,
        recentColors: List<Int>,
        onStateChanged: () -> Unit,
        onOpenBrushStudio: () -> Unit,
        onSwapColors: () -> Unit,
        onTriggerEinkFlash: () -> Unit,
        onImportSettingsTxt: () -> Unit,
        onExportSettingsTxt: () -> Unit,
        onResetAllSettings: () -> Unit,
        registerDialog: (Dialog) -> Unit,
        onPickSafMirrorTree: (() -> Unit)? = null,
        onClearSafMirrorTree: (() -> Unit)? = null
    ) {
        val d = Dialog(context)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        d.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        val secure = runCatching { AppLockManager.getInstance(context).shouldUseFlagSecure() }.getOrDefault(false)
        if (secure) d.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)

        val bg = Color.parseColor(if (isDarkTheme) "#0E0E12" else "#FFFFFF")
        val card = Color.parseColor(if (isDarkTheme) "#14161D" else "#F8FAFC")
        val stroke = Color.parseColor(if (isDarkTheme) "#262D40" else "#CBD5E1")
        val fg = Color.parseColor(if (isDarkTheme) "#F8FAFC" else "#0F172A")
        val muted = Color.parseColor(if (isDarkTheme) "#94A3B8" else "#475569")
        val accent = Color.parseColor(if (isDarkTheme) "#06B6D4" else "#0891B2")

        fun dp(v: Int) = (v * context.resources.displayMetrics.density).toInt()
        fun pill(f: Int, s: Int, r: Float) = GradientDrawable().apply {
            setColor(f); setStroke(dp(1).coerceAtLeast(1), s); cornerRadius = r * context.resources.displayMetrics.density
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = pill(bg, stroke, 16f)
            setPadding(dp(14), dp(12), dp(14), dp(14))
        }

        // Sticky Top Bar + Overflow ⋮ menu
        val topBar = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        topBar.addView(TextView(context).apply {
            text = "Sketch Settings"; textSize = 16f; typeface = Typeface.DEFAULT_BOLD; setTextColor(fg)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        topBar.addView(Button(context).apply {
            text = "⋮"; isAllCaps = false; textSize = 16f; setTextColor(fg)
            background = pill(card, stroke, 8f); setPadding(dp(8), dp(2), dp(8), dp(2))
            setOnClickListener {
                val md = Dialog(context); md.requestWindowFeature(Window.FEATURE_NO_TITLE)
                md.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                val box = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL; background = pill(bg, stroke, 14f); setPadding(dp(14), dp(12), dp(14), dp(12))
                }
                box.addView(TextView(context).apply {
                    text = "Settings Backup (.txt)"; textSize = 14f; typeface = Typeface.DEFAULT_BOLD; setTextColor(fg); setPadding(0, 0, 0, dp(8))
                })
                fun menuItem(label: String, danger: Boolean = false, act: () -> Unit) {
                    box.addView(Button(context).apply {
                        text = label; isAllCaps = false; textSize = 12.5f; gravity = Gravity.START or Gravity.CENTER_VERTICAL
                        setTextColor(if (danger) Color.parseColor("#EF4444") else fg)
                        background = pill(card, if (danger) Color.parseColor("#EF4444") else stroke, 8f)
                        setPadding(dp(10), dp(8), dp(10), dp(8))
                        setOnClickListener { md.dismiss(); act() }
                    }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) })
                }
                menuItem("Import all settings (.txt)") { d.dismiss(); onImportSettingsTxt() }
                menuItem("Export all settings (.txt)") { d.dismiss(); onExportSettingsTxt() }
                menuItem("Reset all settings", danger = true) {
                    val cd = Dialog(context); cd.requestWindowFeature(Window.FEATURE_NO_TITLE)
                    cd.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                    val cBox = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL; background = pill(bg, stroke, 14f); setPadding(dp(14), dp(12), dp(14), dp(12))
                    }
                    cBox.addView(TextView(context).apply {
                        text = "Reset all Sketch settings to defaults? Saved projects are kept."; textSize = 13f; setTextColor(fg); setPadding(0, 0, 0, dp(10))
                    })
                    val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                    row.addView(Button(context).apply {
                        text = "Cancel"; isAllCaps = false; setTextColor(fg); background = pill(card, stroke, 8f); setOnClickListener { cd.dismiss() }
                    }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
                    row.addView(Button(context).apply {
                        text = "Reset"; isAllCaps = false; setTextColor(Color.WHITE); background = pill(Color.parseColor("#EF4444"), Color.parseColor("#EF4444"), 8f)
                        setOnClickListener { cd.dismiss(); d.dismiss(); onResetAllSettings() }
                    }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    cBox.addView(row); cd.setContentView(cBox); registerDialog(cd); cd.show()
                }
                md.setContentView(box)
                md.window?.setLayout((context.resources.displayMetrics.widthPixels * 0.84f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
                registerDialog(md); md.show()
            }
        }, LinearLayout.LayoutParams(dp(42), dp(36)).apply { marginEnd = dp(6) })
        topBar.addView(Button(context).apply {
            text = "Done"; isAllCaps = false; textSize = 11.5f; setTextColor(Color.WHITE)
            background = pill(accent, accent, 8f); setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener { d.dismiss() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)))
        root.addView(topBar)

        // Sticky Live S-curve Brush Preview Header
        val strokePreview = SketchStrokePreviewView(context)
        fun refreshPreview() {
            strokePreview.tip = engine.activeTip
            strokePreview.colorArgb = engine.activeColor
            strokePreview.diameterPx = if (engine.pixelArtMode) engine.pixelArtBrushSize else engine.brushSizePx
            strokePreview.opacityPct = if (engine.pixelArtMode) engine.pixelArtOpacityPct else engine.brushOpacityPct
            strokePreview.isDarkTheme = isDarkTheme
            strokePreview.checkerBrightness = state.checkerBrightness
            strokePreview.pixelArtMode = engine.pixelArtMode
            strokePreview.pixelArtAntiAlias = engine.pixelArtAntiAlias
        }
        refreshPreview()
        root.addView(strokePreview, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(72)).apply { topMargin = dp(8); bottomMargin = dp(8) })

        val scroll = ScrollView(context)
        val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(420)))

        fun addSection(title: String) {
            body.addView(TextView(context).apply {
                text = title; textSize = 12f; typeface = Typeface.DEFAULT_BOLD; setTextColor(accent)
                setPadding(0, dp(10), 0, dp(4))
            })
        }
        fun addToggle(title: String, sub: String? = null, initial: Boolean, onFlip: (Boolean) -> Unit) {
            val cb = CheckBox(context).apply {
                text = if (sub != null) "$title\n$sub" else title
                isChecked = initial; setTextColor(fg); textSize = 12f
                setOnCheckedChangeListener { _, v -> onFlip(v); refreshPreview(); onStateChanged() }
            }
            body.addView(cb, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(2) })
        }
        fun addSlider(label: String, maxVal: Int, cur: Int, unit: String = "", onVal: (Int) -> Unit) {
            val tv = TextView(context).apply {
                text = "$label: $cur$unit"; textSize = 11f; typeface = Typeface.MONOSPACE; setTextColor(muted)
            }
            val sb = SeekBar(context).apply {
                max = maxVal; progress = cur.coerceIn(0, maxVal)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                        if (fromUser) { tv.text = "$label: $p$unit"; onVal(p); refreshPreview(); onStateChanged() }
                    }
                    override fun onStartTrackingTouch(s: SeekBar?) {}
                    override fun onStopTrackingTouch(s: SeekBar?) {}
                })
            }
            body.addView(tv); body.addView(sb)
        }
        fun addSegmentRow(options: List<Pair<String, Boolean>>, onPick: (Int) -> Unit) {
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(2), 0, dp(6)) }
            options.forEachIndexed { idx, (lbl, active) ->
                row.addView(Button(context).apply {
                    text = lbl; isAllCaps = false; textSize = 11f
                    setTextColor(if (active) Color.WHITE else fg)
                    background = pill(if (active) accent else card, if (active) accent else stroke, 8f)
                    setOnClickListener { onPick(idx); d.dismiss(); show(context, engine, state, isDarkTheme, recentColors, onStateChanged, onOpenBrushStudio, onSwapColors, onTriggerEinkFlash, onImportSettingsTxt, onExportSettingsTxt, onResetAllSettings, registerDialog) }
                }, LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginEnd = dp(4) })
            }
            body.addView(row)
        }

        // 1. Drawing
        addSection("Drawing")
        addSegmentRow(listOf("Regular" to !engine.pixelArtMode, "Pixel-Art" to engine.pixelArtMode)) { idx ->
            engine.pixelArtMode = idx == 1; onStateChanged()
        }
        body.addView(Button(context).apply {
            text = "Brush Tip: ${engine.activeTip.name}  (Open Tip Studio)"
            isAllCaps = false; textSize = 12f; setTextColor(fg); background = pill(card, stroke, 8f)
            setOnClickListener { d.dismiss(); onOpenBrushStudio() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) })
        val brushSwRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(2), 0, dp(6)) }
        recentColors.take(8).forEach { col ->
            brushSwRow.addView(View(context).apply {
                background = pill(if (Color.alpha(col) == 0) Color.TRANSPARENT else col, if (col == engine.activeColor) accent else stroke, 6f)
                setOnClickListener { engine.activeColor = col; refreshPreview(); onStateChanged() }
            }, LinearLayout.LayoutParams(0, dp(26), 1f).apply { marginEnd = dp(3) })
        }
        brushSwRow.addView(Button(context).apply {
            text = "⇄"; isAllCaps = false; setTextColor(fg); background = pill(card, stroke, 6f)
            setOnClickListener { onSwapColors(); refreshPreview() }
        }, LinearLayout.LayoutParams(dp(36), dp(26)))
        body.addView(brushSwRow)
        addSlider("Brush Diameter", 140, engine.brushSizePx.toInt().coerceIn(1, 140), " px") { engine.brushSizePx = it.coerceAtLeast(1).toFloat() }
        addSlider("Color Opacity", 100, engine.brushOpacityPct, "%") { engine.brushOpacityPct = it.coerceIn(5, 100) }
        addToggle("Tool Edge Anti-Aliasing", null, state.toolEdgeAA) { state.toolEdgeAA = it }
        addToggle("Scale Brush with Zoom", null, state.brushSizeScaling) { state.brushSizeScaling = it }

        // 2. Background & Canvas
        addSection("Background & Canvas")
        addSlider("Background Opacity", 255, engine.backgroundOpacity) { engine.backgroundOpacity = it }
        body.addView(TextView(context).apply { text = "Grid Mode"; textSize = 11f; setTextColor(muted) })
        addSegmentRow(SketchEngine.GridMode.values().map { it.name.take(5) to (engine.gridMode == it) }) { idx ->
            engine.gridMode = SketchEngine.GridMode.values()[idx]; onStateChanged()
        }
        addSlider("Grid Size", 240, engine.gridSizePx.coerceIn(8, 240), " px") { engine.gridSizePx = it.coerceAtLeast(8) }
        addSlider("Grid Contrast", 100, engine.gridContrastPct, "%") { engine.gridContrastPct = it.coerceIn(5, 100) }
        addToggle("Ferrite Export Watermark (optional)", "Off by default", state.ferriteWatermark) { state.ferriteWatermark = it }
        body.addView(TextView(context).apply { text = "New Canvas Default"; textSize = 11f; setTextColor(muted) })
        addSegmentRow(listOf("Auto" to (state.newCanvasPreset == "AUTO"), "Reduced" to (state.newCanvasPreset == "AUTO_REDUCED"), "Manual" to (state.newCanvasPreset == "MANUAL"))) { idx ->
            state.newCanvasPreset = listOf("AUTO", "AUTO_REDUCED", "MANUAL")[idx]; onStateChanged()
        }

        // 3. Appearance
        addSection("Appearance")
        body.addView(TextView(context).apply { text = "UI Elements Shape"; textSize = 11f; setTextColor(muted) })
        addSegmentRow(listOf("Squircle" to (state.buttonShapeName == "SQUIRCLE"), "Circle" to (state.buttonShapeName == "CIRCLE"), "Rectangle" to (state.buttonShapeName == "RECTANGLE"))) { idx ->
            state.buttonShapeName = listOf("SQUIRCLE", "CIRCLE", "RECTANGLE")[idx]; onStateChanged()
        }
        addSlider("Checkerboard Brightness", 100, state.checkerBrightness, "%") { state.checkerBrightness = it }
        body.addView(TextView(context).apply { text = "Palette Ribbon Rows"; textSize = 11f; setTextColor(muted) })
        addSegmentRow(listOf("1 Row" to (state.paletteRows == 1), "2 Rows" to (state.paletteRows == 2), "3 Rows" to (state.paletteRows == 3))) { idx ->
            state.paletteRows = idx + 1; onStateChanged()
        }
        addToggle("Place Palette Ribbon at Top", null, state.paletteAtTop) { state.paletteAtTop = it }
        addToggle("Show Tool Strip", null, state.showToolStrip) { state.showToolStrip = it }
        addToggle("Place Tool Strip at Top", "Recommended near top gestures", state.placeToolStripAtTop) { state.placeToolStripAtTop = it }
        addToggle("Show Palette Ribbon", null, state.showPaletteRibbon) { state.showPaletteRibbon = it }
        addToggle("Show Layers Button", null, state.showLayersBtn) { state.showLayersBtn = it }
        addToggle("Show Menu Button", null, state.showMenuBtn) { state.showMenuBtn = it }
        addToggle("Show Floating Tool Selector", null, state.showFloatingToolSelector) { state.showFloatingToolSelector = it }
        addToggle("Show Floating Color Selector", null, state.showFloatingColorSelector) { state.showFloatingColorSelector = it }
        addToggle("Show Help Tips & Hints", null, state.showHelpMessages) { state.showHelpMessages = it }
        addToggle("Show Status Bar", null, state.showStatusBar) { state.showStatusBar = it }
        addToggle("Show System Navigation Bar", null, state.showNavBar) { state.showNavBar = it }

        // 4. Behavior
        addSection("Behavior")
        addToggle("Two-Finger Zoom", null, state.twoFingerZoom) { state.twoFingerZoom = it }
        addToggle("Lock Canvas Rotation", null, engine.rotationLocked) { engine.rotationLocked = it }
        addToggle("On-Canvas Resize Handles", null, state.allowCanvasResizeHandles) { state.allowCanvasResizeHandles = it }
        addToggle("Allow Canvas Pan Outside Transform Frame", null, state.allowPanOutsideTransform) { state.allowPanOutsideTransform = it }
        addToggle("Back-Key Undo", null, state.backKeyUndo) { state.backKeyUndo = it }
        addToggle("Two-Finger Tap Undo", null, state.twoFingerTapUndo) { state.twoFingerTapUndo = it }
        addToggle("Pipette Hold Shortcut", null, state.pipetteHoldEnabled) { state.pipetteHoldEnabled = it }
        addSlider("Pipette Hold Delay", 1200, state.eyedropperHoldMs.coerceIn(250, 1200), " ms") { state.eyedropperHoldMs = it.coerceIn(250, 1200) }
        addToggle("Volume Buttons Undo / Redo", null, state.volumeShortcuts) { state.volumeShortcuts = it }
        addSlider("Offset Brush Cursor Speed", 22, (state.offsetCursorSpeed * 10f).toInt().coerceIn(4, 22), "x/10") { state.offsetCursorSpeed = it.coerceIn(4, 22) / 10f }
        addToggle("Fill Across All Layers Outline", null, engine.fillAllLayersOutline) { engine.fillAllLayersOutline = it }
        addToggle("Save Undo History (.fsh)", null, state.saveProjectHistory) { state.saveProjectHistory = it }
        addToggle("Automatically Open Last Project", null, state.autoOpenLast) { state.autoOpenLast = it }

        // 5. Device & Pixel Art & Autosaves
        addSection("Device")
        addToggle("Keep Screen On", null, state.keepScreenOn) { state.keepScreenOn = it }
        addToggle("Maximum Screen Brightness", null, state.maxBrightness) { state.maxBrightness = it }
        body.addView(TextView(context).apply { text = "Screen Orientation"; textSize = 11f; setTextColor(muted) })
        addSegmentRow(listOf("Auto" to (state.orientationMode == "AUTO"), "Portrait" to (state.orientationMode == "PORTRAIT"), "Landscape" to (state.orientationMode == "LANDSCAPE"))) { idx ->
            state.orientationMode = listOf("AUTO", "PORTRAIT", "LANDSCAPE")[idx]; onStateChanged()
        }
        addToggle("Vibration / Haptic Feedback", null, state.hapticsEnabled) { state.hapticsEnabled = it }
        addToggle("Stylus-Only Draw Gate", "Fingers always pan", state.stylusOnlyMode) { state.stylusOnlyMode = it }
        addToggle("Hardware Acceleration (GPU Canvas)", null, state.hwAccelEnabled) { state.hwAccelEnabled = it }
        body.addView(Button(context).apply {
            text = "Run E-Ink Screen Flash Clean"; isAllCaps = false; textSize = 11.5f; setTextColor(fg)
            background = pill(card, stroke, 8f); setOnClickListener { onTriggerEinkFlash() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) })

        addSection("Pixel-Art Mode & Autosaves")
        addSlider("Pixel-Art Zoom Threshold", 16, engine.pixelArtZoomThreshold.toInt().coerceIn(2, 16), "x") { engine.pixelArtZoomThreshold = it.coerceAtLeast(2).toFloat() }
        addSlider("Pixel Brush Size", 24, engine.pixelArtBrushSize.toInt().coerceIn(1, 24), " px") { engine.pixelArtBrushSize = it.coerceAtLeast(1).toFloat() }
        addSlider("Pixel Opacity", 100, engine.pixelArtOpacityPct, "%") { engine.pixelArtOpacityPct = it.coerceIn(5, 100) }
        addToggle("Pixel-Art Anti-Aliasing", null, engine.pixelArtAntiAlias) { engine.pixelArtAntiAlias = it }
        addSlider("Autosaves Kept (0 = Off)", 20, state.autosaveCount.coerceIn(0, 20), " saves") { state.autosaveCount = it.coerceIn(0, 20) }
        if (onPickSafMirrorTree != null) {
            addSection("Cloud / SAF Auto-Backup Mirror")
            val mirrorLabel = if (state.safMirrorTreeUri.isBlank()) "No mirror folder selected (manual saves stay local)" else "Mirror active: " + state.safMirrorTreeUri.takeLast(36)
            body.addView(TextView(context).apply { text = mirrorLabel; textSize = 10.5f; setTextColor(muted) })
            val mirrorRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(4), 0, dp(6)) }
            mirrorRow.addView(Button(context).apply {
                text = if (state.safMirrorTreeUri.isBlank()) "Choose SAF Folder" else "Change Folder"
                isAllCaps = false; textSize = 11.5f; setTextColor(fg); background = pill(card, stroke, 8f)
                setOnClickListener { onPickSafMirrorTree() }
            }, LinearLayout.LayoutParams(0, dp(40), 1f).apply { marginEnd = dp(4) })
            if (state.safMirrorTreeUri.isNotBlank() && onClearSafMirrorTree != null) {
                mirrorRow.addView(Button(context).apply {
                    text = "Disable"; isAllCaps = false; textSize = 11.5f; setTextColor(fg); background = pill(card, stroke, 8f)
                    setOnClickListener { onClearSafMirrorTree(); d.dismiss() }
                }, LinearLayout.LayoutParams(dp(84), dp(40)))
            }
            body.addView(mirrorRow)
        }

        d.setContentView(root)
        d.window?.setLayout((context.resources.displayMetrics.widthPixels * 0.95f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        registerDialog(d)
        d.show()
    }
}
