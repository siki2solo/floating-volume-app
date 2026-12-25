package com.example.floatingvolume.sketch

import com.example.floatingvolume.AppLockManager
import com.example.floatingvolume.BuildConfig
import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import java.io.File
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Studio modal sheets & floating quick popovers:
 * - Brush Tip Studio (Dual Stamp + S-curve previews, Presets/Tip Shape/Dynamics/Pixel IO)
 * - Flicker-Free Thumbnail Layers Manager + Color Adjustments + On-Canvas Quick Popover
 * - 3x3 Anchor Canvas Resize / Crop Sheet
 * - Export & Interop Sheet (PNG, JPEG, Pixel-Art, Crop Fragment, .ora, .zip w/ history, PDF, Share, Send to Ferrite Chat)
 * - Speedpaint .mp4 Scrubber & Exporter
 * - Customizable Tool Strip Order Sheet
 */
object SketchStudioSheets {

    private fun makeModal(context: Context, isDark: Boolean, registerDialog: (Dialog) -> Unit): Pair<Dialog, LinearLayout> {
        val d = Dialog(context)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        d.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        val secure = runCatching { AppLockManager.getInstance(context).shouldUseFlagSecure() }.getOrDefault(false)
        if (secure) d.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val bg = Color.parseColor(if (isDark) "#0E0E12" else "#FFFFFF")
        val stroke = Color.parseColor(if (isDark) "#262D40" else "#CBD5E1")
        val dp1 = (context.resources.displayMetrics.density).toInt().coerceAtLeast(1)
        val pad = (14 * context.resources.displayMetrics.density).toInt()
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(bg); setStroke(dp1, stroke); cornerRadius = 16f * context.resources.displayMetrics.density
            }
            setPadding(pad, pad, pad, pad)
        }
        d.setContentView(root)
        d.window?.setLayout((context.resources.displayMetrics.widthPixels * 0.95f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        registerDialog(d)
        return Pair(d, root)
    }

    private fun pill(context: Context, fill: Int, stroke: Int, radiusDp: Float): GradientDrawable = GradientDrawable().apply {
        setColor(fill)
        setStroke(context.resources.displayMetrics.density.toInt().coerceAtLeast(1), stroke)
        cornerRadius = radiusDp * context.resources.displayMetrics.density
    }

    private fun dp(context: Context, v: Int): Int = (v * context.resources.displayMetrics.density).toInt()

    // ------------------------------------------------------------------
    // 1. FULL BRUSH TIP STUDIO (4 Tabs + Dual Live Preview)
    // ------------------------------------------------------------------

    fun showBrushStudioDialog(
        context: Context,
        engine: SketchEngine,
        isDarkTheme: Boolean,
        checkerBrightness: Int,
        favoriteTipIds: MutableSet<String>,
        onTipUpdated: () -> Unit,
        onImportTipTxt: () -> Unit,
        onExportTipTxt: () -> Unit,
        registerDialog: (Dialog) -> Unit
    ) {
        val (d, root) = makeModal(context, isDarkTheme, registerDialog)
        val fg = Color.parseColor(if (isDarkTheme) "#F8FAFC" else "#0F172A")
        val muted = Color.parseColor(if (isDarkTheme) "#94A3B8" else "#475569")
        val card = Color.parseColor(if (isDarkTheme) "#14161D" else "#F8FAFC")
        val stroke = Color.parseColor(if (isDarkTheme) "#262D40" else "#CBD5E1")
        val accent = Color.parseColor(if (isDarkTheme) "#06B6D4" else "#0891B2")

        // Header
        val hdr = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        hdr.addView(TextView(context).apply {
            text = "Brush Tip Studio"; textSize = 16f; typeface = Typeface.DEFAULT_BOLD; setTextColor(fg)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        hdr.addView(Button(context).apply {
            text = "Done"; isAllCaps = false; textSize = 11.5f; setTextColor(Color.WHITE)
            background = pill(context, accent, accent, 8f); setPadding(dp(context, 10), dp(context, 4), dp(context, 10), dp(context, 4))
            setOnClickListener { d.dismiss() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 36)))
        root.addView(hdr)

        // Dual Preview Row (Single Stamp + S-Curve Stroke + Cost pill)
        val previewRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(context, 8), 0, dp(context, 4)) }
        val stampView = SketchSingleStampPreviewView(context)
        val strokeView = SketchStrokePreviewView(context)
        previewRow.addView(stampView, LinearLayout.LayoutParams(dp(context, 72), dp(context, 72)).apply { marginEnd = dp(context, 6) })
        previewRow.addView(strokeView, LinearLayout.LayoutParams(0, dp(context, 72), 1f))
        root.addView(previewRow)

        val costTv = TextView(context).apply { typeface = Typeface.MONOSPACE; textSize = 10.5f; setPadding(0, 0, 0, dp(context, 6)) }
        root.addView(costTv)

        fun refreshPreviews() {
            val t = engine.activeTip
            stampView.tip = t; stampView.colorArgb = engine.activeColor; stampView.opacityPct = engine.brushOpacityPct
            stampView.isDarkTheme = isDarkTheme; stampView.checkerBrightness = checkerBrightness; stampView.pixelArtMode = engine.pixelArtMode
            strokeView.tip = t; strokeView.colorArgb = engine.activeColor; strokeView.diameterPx = engine.brushSizePx
            strokeView.opacityPct = engine.brushOpacityPct; strokeView.isDarkTheme = isDarkTheme
            strokeView.checkerBrightness = checkerBrightness; strokeView.pixelArtMode = engine.pixelArtMode
            val est = SketchBrushEngine.estimateStrokeCost(t, engine.brushSizePx, 280f)
            val loadTxt = if (est.highLoadWarning) "HIGH LOAD" else if (est.estimatedMs > 8f) "MEDIUM" else "FAST"
            costTv.text = "${t.name} · ${String.format(Locale.US, "%.1f", est.estimatedMs)} ms · ${est.stampCount} stamps · $loadTxt"
            costTv.setTextColor(Color.parseColor(if (est.highLoadWarning) "#EF4444" else if (est.estimatedMs > 8f) "#F59E0B" else "#22C55E"))
            onTipUpdated()
        }
        refreshPreviews()

        // 4 Tabs
        var activeTab = 0 // 0=Presets, 1=Shape, 2=Dynamics, 3=Pixel/IO
        var presetFilter = "All"
        val tabBar = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(context, 2), 0, dp(context, 6)) }
        val scroll = ScrollView(context)
        val tabBody = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(tabBody)
        root.addView(tabBar)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 340)))

        fun mutateTip(block: (SketchBrushEngine.BrushTipConfig) -> SketchBrushEngine.BrushTipConfig) {
            val updated = block(engine.activeTip).sanitized()
            engine.activeTip = updated
            val idx = engine.customTips.indexOfFirst { it.id == updated.id }
            if (idx >= 0) engine.customTips[idx] = updated
            refreshPreviews()
        }

        fun sliderRow(parent: LinearLayout, label: String, maxV: Int, cur: Int, unit: String = "", onVal: (Int) -> Unit) {
            val tv = TextView(context).apply { text = "$label: $cur$unit"; textSize = 11f; typeface = Typeface.MONOSPACE; setTextColor(muted) }
            val sb = SeekBar(context).apply {
                max = maxV; progress = cur.coerceIn(0, maxV)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                        if (fromUser) { tv.text = "$label: $p$unit"; onVal(p) }
                    }
                    override fun onStartTrackingTouch(s: SeekBar?) {}
                    override fun onStopTrackingTouch(s: SeekBar?) {}
                })
            }
            parent.addView(tv); parent.addView(sb)
        }

        fun renderTab() {
            tabBar.removeAllViews()
            listOf("Presets", "Tip Shape", "Dynamics", "Pixel / IO").forEachIndexed { idx, lbl ->
                val sel = idx == activeTab
                tabBar.addView(Button(context).apply {
                    text = lbl; isAllCaps = false; textSize = 11f
                    setTextColor(if (sel) Color.WHITE else fg)
                    background = pill(context, if (sel) accent else card, if (sel) accent else stroke, 8f)
                    setOnClickListener { activeTab = idx; renderTab() }
                }, LinearLayout.LayoutParams(0, dp(context, 34), 1f).apply { marginEnd = dp(context, 4) })
            }
            tabBody.removeAllViews()

            when (activeTab) {
                0 -> {
                    // Category filter + Duplicate button
                    val catRow = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
                    val catInner = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                    listOf("All", "Ink", "Paint", "Texture", "FX", "Custom", "Fav ★").forEach { cat ->
                        val sel = presetFilter == cat
                        catInner.addView(Button(context).apply {
                            text = cat; isAllCaps = false; textSize = 10.5f
                            setTextColor(if (sel) Color.WHITE else fg)
                            background = pill(context, if (sel) accent else card, if (sel) accent else stroke, 8f)
                            setPadding(dp(context, 8), 0, dp(context, 8), 0)
                            setOnClickListener { presetFilter = cat; renderTab() }
                        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 30)).apply { marginEnd = dp(context, 4) })
                    }
                    catRow.addView(catInner)
                    tabBody.addView(catRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(context, 6) })

                    val dupBtn = Button(context).apply {
                        text = "+ Duplicate Active Tip as Custom"; isAllCaps = false; textSize = 11.5f; setTextColor(Color.WHITE)
                        background = pill(context, accent, accent, 8f)
                        setOnClickListener {
                            val clone = engine.activeTip.copy(
                                id = "custom_" + System.currentTimeMillis().toString().takeLast(6),
                                name = engine.activeTip.name + " Custom",
                                isCustom = true
                            )
                            engine.customTips.add(0, clone)
                            engine.activeTip = clone
                            refreshPreviews(); renderTab()
                        }
                    }
                    tabBody.addView(dupBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(context, 8) })

                    val allTips = (SketchBrushEngine.PRESET_TIPS + engine.customTips).filter { t ->
                        when (presetFilter) {
                            "Ink" -> t.id.contains("ink") || t.id.contains("callig") || t.id.contains("pixel") || t.id.contains("block")
                            "Paint" -> t.id.contains("marker") || t.id.contains("watercolor") || t.id.contains("air")
                            "Texture" -> t.id.contains("pencil") || t.id.contains("charcoal") || t.id.contains("chalk") || t.id.contains("speckle") || t.id.contains("stipple")
                            "FX" -> t.id.contains("neon") || t.id.contains("star") || t.id.contains("high") || t.id.contains("wedge")
                            "Custom" -> t.isCustom
                            "Fav ★" -> favoriteTipIds.contains(t.id)
                            else -> true
                        }
                    }
                    var idx = 0
                    while (idx < allTips.size) {
                        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                        for (c in 0 until 2) {
                            val item = allTips.getOrNull(idx + c)
                            if (item == null) {
                                row.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
                            } else {
                                val selected = engine.activeTip.id == item.id
                                val box = LinearLayout(context).apply {
                                    orientation = LinearLayout.VERTICAL
                                    background = pill(context, card, if (selected) accent else stroke, 10f)
                                    setPadding(dp(context, 6), dp(context, 6), dp(context, 6), dp(context, 6))
                                    setOnClickListener { engine.activeTip = item; refreshPreviews(); renderTab() }
                                }
                                val darkFlag = isDarkTheme
                                val checkerVal = checkerBrightness
                                val miniPrev = SketchStrokePreviewView(context).apply {
                                    tip = item; colorArgb = engine.activeColor; diameterPx = 12f
                                    opacityPct = 100; this.isDarkTheme = darkFlag; this.checkerBrightness = checkerVal
                                }
                                box.addView(miniPrev, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 38)).apply { bottomMargin = dp(context, 4) })
                                val tRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                                tRow.addView(TextView(context).apply {
                                    text = item.name; textSize = 11f; typeface = Typeface.DEFAULT_BOLD; setTextColor(fg); maxLines = 1
                                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                                })
                                tRow.addView(TextView(context).apply {
                                    val fav = favoriteTipIds.contains(item.id)
                                    text = if (fav) "★" else "☆"; textSize = 14f
                                    setTextColor(Color.parseColor(if (fav) "#F59E0B" else "#64748B"))
                                    setOnClickListener {
                                        if (!favoriteTipIds.add(item.id)) favoriteTipIds.remove(item.id)
                                        renderTab()
                                    }
                                })
                                box.addView(tRow)
                                if (item.isCustom) {
                                    val actRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                                    actRow.addView(TextView(context).apply {
                                        text = "Rename"; textSize = 9.5f; setTextColor(accent); setPadding(0, dp(context, 2), dp(context, 8), 0)
                                        setOnClickListener {
                                            val rd = makeModal(context, isDarkTheme, registerDialog)
                                            val et = EditText(context).apply { setText(item.name); setTextColor(fg) }
                                            rd.second.addView(et)
                                            rd.second.addView(Button(context).apply {
                                                text = "Save Name"; isAllCaps = false; setTextColor(Color.WHITE); background = pill(context, accent, accent, 8f)
                                                setOnClickListener {
                                                    val renamed = item.copy(name = et.text.toString().trim().ifBlank { item.name }.take(48))
                                                    val ci = engine.customTips.indexOfFirst { it.id == item.id }
                                                    if (ci >= 0) engine.customTips[ci] = renamed
                                                    if (engine.activeTip.id == item.id) engine.activeTip = renamed
                                                    rd.first.dismiss(); refreshPreviews(); renderTab()
                                                }
                                            })
                                            rd.first.show()
                                        }
                                    })
                                    actRow.addView(TextView(context).apply {
                                        text = "Delete"; textSize = 9.5f; setTextColor(Color.parseColor("#EF4444")); setPadding(0, dp(context, 2), 0, 0)
                                        setOnClickListener {
                                            engine.customTips.removeAll { it.id == item.id }
                                            if (engine.activeTip.id == item.id) engine.activeTip = SketchBrushEngine.PRESET_TIPS.first()
                                            refreshPreviews(); renderTab()
                                        }
                                    })
                                    box.addView(actRow)
                                }
                                row.addView(box, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                                    if (c == 0) marginEnd = dp(context, 6)
                                })
                            }
                        }
                        tabBody.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(context, 6) })
                        idx += 2
                    }
                }
                1 -> {
                    tabBody.addView(TextView(context).apply { text = "Stamp Shape"; textSize = 11f; setTextColor(muted) })
                    val shapeWrap = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
                    val shapeRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                    SketchBrushEngine.StampShape.values().forEach { sh ->
                        val sel = engine.activeTip.shape == sh
                        shapeRow.addView(Button(context).apply {
                            text = sh.name.replace('_', ' '); isAllCaps = false; textSize = 10.5f
                            setTextColor(if (sel) Color.WHITE else fg)
                            background = pill(context, if (sel) accent else card, if (sel) accent else stroke, 8f)
                            setOnClickListener { mutateTip { it.copy(shape = sh) }; renderTab() }
                        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 34)).apply { marginEnd = dp(context, 4) })
                    }
                    shapeWrap.addView(shapeRow)
                    tabBody.addView(shapeWrap, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(context, 6) })

                    tabBody.addView(TextView(context).apply { text = "Blend Mode"; textSize = 11f; setTextColor(muted) })
                    val bmRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                    SketchBrushEngine.BlendMode.values().forEach { bm ->
                        val sel = engine.activeTip.blendMode == bm
                        bmRow.addView(Button(context).apply {
                            text = bm.name; isAllCaps = false; textSize = 10.5f
                            setTextColor(if (sel) Color.WHITE else fg)
                            background = pill(context, if (sel) accent else card, if (sel) accent else stroke, 8f)
                            setOnClickListener { mutateTip { it.copy(blendMode = bm) }; renderTab() }
                        }, LinearLayout.LayoutParams(0, dp(context, 32), 1f).apply { marginEnd = dp(context, 4) })
                    }
                    tabBody.addView(bmRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(context, 6) })

                    tabBody.addView(CheckBox(context).apply {
                        text = "Follow Stroke Direction (Angle Mode)"
                        isChecked = engine.activeTip.angleMode == SketchBrushEngine.AngleMode.FOLLOW_STROKE
                        setTextColor(fg); textSize = 12f
                        setOnCheckedChangeListener { _, v ->
                            mutateTip { it.copy(angleMode = if (v) SketchBrushEngine.AngleMode.FOLLOW_STROKE else SketchBrushEngine.AngleMode.FIXED) }
                        }
                    })
                    sliderRow(tabBody, "Spacing", 200, engine.activeTip.spacingPct.toInt(), "%") { v -> mutateTip { it.copy(spacingPct = v.coerceAtLeast(4).toFloat()) } }
                    sliderRow(tabBody, "Blur Softness Steps", 6, engine.activeTip.blurSteps) { v -> mutateTip { it.copy(blurSteps = v) } }
                    sliderRow(tabBody, "Base Angle", 360, engine.activeTip.baseAngleDeg.toInt(), "°") { v -> mutateTip { it.copy(baseAngleDeg = v.toFloat()) } }
                    sliderRow(tabBody, "Angle Jitter", 180, engine.activeTip.angleJitterDeg.toInt(), "°") { v -> mutateTip { it.copy(angleJitterDeg = v.toFloat()) } }
                    sliderRow(tabBody, "Start Diameter", 100, engine.activeTip.startDiameterPct.toInt(), "%") { v -> mutateTip { it.copy(startDiameterPct = v.coerceAtLeast(5).toFloat()) } }
                    sliderRow(tabBody, "Start Opacity", 100, engine.activeTip.startOpacityPct.toInt(), "%") { v -> mutateTip { it.copy(startOpacityPct = v.coerceAtLeast(5).toFloat()) } }
                    sliderRow(tabBody, "Diameter Jitter", 80, engine.activeTip.diameterJitterPct.toInt(), "%") { v -> mutateTip { it.copy(diameterJitterPct = v.toFloat()) } }
                    sliderRow(tabBody, "Opacity Jitter", 80, engine.activeTip.opacityJitterPct.toInt(), "%") { v -> mutateTip { it.copy(opacityJitterPct = v.toFloat()) } }
                    sliderRow(tabBody, "Position Scatter", 150, engine.activeTip.positionJitterPct.toInt(), "%") { v -> mutateTip { it.copy(positionJitterPct = v.toFloat()) } }
                }
                2 -> {
                    sliderRow(tabBody, "Stroke Stabilization", 92, (engine.activeTip.stabilization * 100f).toInt(), "%") { v -> mutateTip { it.copy(stabilization = v / 100f) } }
                    sliderRow(tabBody, "Lag Compensation", 100, (engine.activeTip.lagCompensation * 100f).toInt(), "%") { v -> mutateTip { it.copy(lagCompensation = v / 100f) } }

                    fun modBlock(title: String, mod: SketchBrushEngine.DynamicModifier, applyMod: (SketchBrushEngine.DynamicModifier) -> Unit) {
                        var cur = mod
                        tabBody.addView(CheckBox(context).apply {
                            text = title; isChecked = cur.enabled; setTextColor(fg); textSize = 12f
                            setOnCheckedChangeListener { _, on -> cur = cur.copy(enabled = on); applyMod(cur) }
                        })
                        sliderRow(tabBody, "  Strength", 100, cur.strengthPct.toInt(), "%") { v -> cur = cur.copy(strengthPct = v.toFloat()); applyMod(cur) }
                        sliderRow(tabBody, "  Floor Limit", 100, cur.floorPct.toInt(), "%") { v -> cur = cur.copy(floorPct = v.toFloat()); applyMod(cur) }
                    }
                    modBlock("Pressure -> Size", engine.activeTip.pressureSize) { m -> mutateTip { it.copy(pressureSize = m) } }
                    modBlock("Pressure -> Opacity", engine.activeTip.pressureOpacity) { m -> mutateTip { it.copy(pressureOpacity = m) } }
                    modBlock("Speed -> Size", engine.activeTip.speedSize) { m -> mutateTip { it.copy(speedSize = m) } }
                    modBlock("Speed -> Opacity", engine.activeTip.speedOpacity) { m -> mutateTip { it.copy(speedOpacity = m) } }
                    modBlock("Touch Size -> Size", engine.activeTip.touchSizeMod) { m -> mutateTip { it.copy(touchSizeMod = m) } }
                }
                3 -> {
                    tabBody.addView(CheckBox(context).apply {
                        text = "Pixel-Art Crisp Mode"; isChecked = engine.pixelArtMode; setTextColor(fg); textSize = 12.5f
                        setOnCheckedChangeListener { _, on -> engine.pixelArtMode = on; refreshPreviews() }
                    })
                    sliderRow(tabBody, "Crisp Zoom Threshold", 16, engine.pixelArtZoomThreshold.toInt().coerceIn(2, 16), "x") { v -> engine.pixelArtZoomThreshold = v.coerceAtLeast(2).toFloat() }
                    sliderRow(tabBody, "Pixel Brush Size", 24, engine.pixelArtBrushSize.toInt().coerceIn(1, 24), " px") { v -> engine.pixelArtBrushSize = v.coerceAtLeast(1).toFloat(); refreshPreviews() }
                    sliderRow(tabBody, "Pixel Brush Opacity", 100, engine.pixelArtOpacityPct, "%") { v -> engine.pixelArtOpacityPct = v.coerceIn(5, 100); refreshPreviews() }
                    tabBody.addView(CheckBox(context).apply {
                        text = "Pixel-Art Anti-Aliasing"; isChecked = engine.pixelArtAntiAlias; setTextColor(fg); textSize = 12f
                        setOnCheckedChangeListener { _, on -> engine.pixelArtAntiAlias = on; refreshPreviews() }
                    })
                    tabBody.addView(Button(context).apply {
                        text = "Import Brush Tip (.txt · max 4 MiB)"; isAllCaps = false; textSize = 12f; setTextColor(fg)
                        background = pill(context, card, stroke, 8f)
                        setOnClickListener { d.dismiss(); onImportTipTxt() }
                    }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(context, 8); bottomMargin = dp(context, 6) })
                    tabBody.addView(Button(context).apply {
                        text = "Export Active Brush Tip (.txt)"; isAllCaps = false; textSize = 12f; setTextColor(fg)
                        background = pill(context, card, stroke, 8f)
                        setOnClickListener { d.dismiss(); onExportTipTxt() }
                    }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                }
            }
        }
        renderTab()
        d.show()
    }

    // ------------------------------------------------------------------
    // 2. FLICKER-FREE LAYERS MANAGER + LIVE COLOR ADJUSTMENTS
    // ------------------------------------------------------------------

    fun showLayersDialog(
        context: Context,
        engine: SketchEngine,
        isDarkTheme: Boolean,
        onCanvasInvalidated: () -> Unit,
        onPickReferenceImage: () -> Unit,
        registerDialog: (Dialog) -> Unit
    ) {
        val (d, root) = makeModal(context, isDarkTheme, registerDialog)
        val bg = Color.parseColor(if (isDarkTheme) "#0B0D12" else "#FFFFFF")
        val fg = Color.parseColor(if (isDarkTheme) "#F8FAFC" else "#0F172A")
        val muted = Color.parseColor(if (isDarkTheme) "#94A3B8" else "#475569")
        val card = Color.parseColor(if (isDarkTheme) "#14161D" else "#F8FAFC")
        val stroke = Color.parseColor(if (isDarkTheme) "#262D40" else "#CBD5E1")
        val accent = Color.parseColor(if (isDarkTheme) "#06B6D4" else "#0891B2")

        val hdr = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val titleTv = TextView(context).apply {
            text = "Layers (${engine.layers.size}/16)"; textSize = 16f; typeface = Typeface.DEFAULT_BOLD; setTextColor(fg)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        hdr.addView(titleTv)
        hdr.addView(Button(context).apply {
            text = "Done"; isAllCaps = false; textSize = 11.5f; setTextColor(Color.WHITE)
            background = pill(context, accent, accent, 8f); setPadding(dp(context, 10), dp(context, 4), dp(context, 10), dp(context, 4))
            setOnClickListener { d.dismiss() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 36)))
        root.addView(hdr)

        val topBtns = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(context, 6), 0, dp(context, 6)) }
        val scroll = ScrollView(context)
        val listHost = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(listHost)
        root.addView(topBtns)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 390)))

        lateinit var refreshInPlace: () -> Unit

        fun showAdjustmentsDialog(idx: Int) {
            val layer = engine.layers.getOrNull(idx) ?: return
            if (layer.locked) {
                Toast.makeText(context, "Layer is locked", Toast.LENGTH_SHORT).show()
                return
            }
            val (ad, aRoot) = makeModal(context, isDarkTheme, registerDialog)
            val preview = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setBackgroundColor(Color.parseColor("#0A0C12")) }
            aRoot.addView(TextView(context).apply { text = "Color Adjustments · ${layer.name}"; textSize = 14.5f; typeface = Typeface.DEFAULT_BOLD; setTextColor(fg); setPadding(0, 0, 0, dp(context, 6)) })
            aRoot.addView(preview, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 130)).apply { bottomMargin = dp(context, 6) })

            var brightness = 0f
            var contrast = 0f
            var saturation = 1f
            var hue = 0f
            var invert = false
            var grayscale = false
            var binarize = -1

            val thumbSrc = engine.renderLayerThumbnail(idx, 240)
            fun updatePreview() {
                thumbSrc ?: return
                val out = engine.buildAdjustedPreviewBitmap(thumbSrc, invert, brightness, contrast, saturation, hue, grayscale, binarize)
                preview.setImageBitmap(out)
            }
            updatePreview()

            fun adjSeek(lbl: String, maxV: Int, cur: Int, onChange: (Int) -> Unit) {
                aRoot.addView(TextView(context).apply { text = lbl; textSize = 11f; setTextColor(muted) })
                aRoot.addView(SeekBar(context).apply {
                    max = maxV; progress = cur
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(s: SeekBar?, p: Int, f: Boolean) { if (f) { onChange(p); updatePreview() } }
                        override fun onStartTrackingTouch(s: SeekBar?) {}
                        override fun onStopTrackingTouch(s: SeekBar?) {}
                    })
                })
            }
            adjSeek("Brightness (-120..+120)", 240, 120) { brightness = (it - 120).toFloat() }
            adjSeek("Contrast (-60%..+100%)", 160, 60) { contrast = (it - 60) / 100f }
            adjSeek("Saturation (0%..200%)", 200, 100) { saturation = it / 100f }
            adjSeek("Hue Shift (-180°..+180°)", 360, 180) { hue = (it - 180).toFloat() }

            val cbRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            cbRow.addView(CheckBox(context).apply {
                text = "Invert"; setTextColor(fg); textSize = 11.5f; setOnCheckedChangeListener { _, v -> invert = v; updatePreview() }
            })
            cbRow.addView(CheckBox(context).apply {
                text = "Grayscale"; setTextColor(fg); textSize = 11.5f; setOnCheckedChangeListener { _, v -> grayscale = v; updatePreview() }
            })
            cbRow.addView(CheckBox(context).apply {
                text = "Threshold"; setTextColor(fg); textSize = 11.5f; setOnCheckedChangeListener { _, v -> binarize = if (v) 128 else -1; updatePreview() }
            })
            aRoot.addView(cbRow)

            val btns = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(context, 8), 0, 0) }
            btns.addView(Button(context).apply {
                text = "Cancel"; isAllCaps = false; setTextColor(fg); background = pill(context, card, stroke, 8f)
                setOnClickListener { ad.dismiss() }
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(context, 6) })
            btns.addView(Button(context).apply {
                text = "Apply Filter"; isAllCaps = false; setTextColor(Color.WHITE); background = pill(context, accent, accent, 8f)
                setOnClickListener {
                    engine.applyLayerColorFilter(idx, invert, brightness, hue, contrast, saturation, grayscale, binarize)
                    ad.dismiss()
                    onCanvasInvalidated()
                    refreshInPlace()
                }
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            aRoot.addView(btns)
            ad.setOnDismissListener { thumbSrc?.let { if (!it.isRecycled) it.recycle() } }
            ad.show()
        }

        refreshInPlace = {
            val savedY = scroll.scrollY
            titleTv.text = "Layers (${engine.layers.size}/16)"
            topBtns.removeAllViews()
            topBtns.addView(Button(context).apply {
                text = "+ Add Layer"; isAllCaps = false; textSize = 11.5f; setTextColor(Color.WHITE)
                background = pill(context, accent, accent, 8f)
                setOnClickListener {
                    if (!engine.addLayer()) Toast.makeText(context, "RAM limit or max layers", Toast.LENGTH_SHORT).show()
                    onCanvasInvalidated(); refreshInPlace()
                }
            }, LinearLayout.LayoutParams(0, dp(context, 36), 1f).apply { marginEnd = dp(context, 4) })
            topBtns.addView(Button(context).apply {
                text = "Flatten"; isAllCaps = false; textSize = 11.5f; setTextColor(fg)
                background = pill(context, card, stroke, 8f)
                setOnClickListener {
                    if (engine.flattenVisibleLayers()) { onCanvasInvalidated(); refreshInPlace() }
                }
            }, LinearLayout.LayoutParams(0, dp(context, 36), 1f).apply { marginEnd = dp(context, 4) })
            topBtns.addView(Button(context).apply {
                text = if (engine.referenceOverlay == null) "+ Ref Img" else "Clear Ref"
                isAllCaps = false; textSize = 11.5f; setTextColor(fg)
                background = pill(context, card, stroke, 8f)
                setOnClickListener {
                    if (engine.referenceOverlay == null) {
                        d.dismiss(); onPickReferenceImage()
                    } else {
                        engine.clearReferenceImage(); onCanvasInvalidated(); refreshInPlace()
                    }
                }
            }, LinearLayout.LayoutParams(0, dp(context, 36), 1f))

            listHost.removeAllViews()
            engine.referenceOverlay?.let { ref ->
                val rBox = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                    background = pill(context, card, stroke, 10f); setPadding(dp(context, 8), dp(context, 6), dp(context, 8), dp(context, 6))
                }
                rBox.addView(TextView(context).apply {
                    text = "REF OVERLAY (not exported) · ${ref.alphaPct}%"; textSize = 11f; typeface = Typeface.MONOSPACE; setTextColor(accent)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                rBox.addView(Button(context).apply {
                    text = if (ref.visible) "Hide" else "Show"; isAllCaps = false; textSize = 10.5f; setTextColor(fg); background = pill(context, bg, stroke, 6f)
                    setOnClickListener { ref.visible = !ref.visible; onCanvasInvalidated(); refreshInPlace() }
                })
                listHost.addView(rBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(context, 6) })
            }

            engine.layers.indices.reversed().forEach { idx ->
                val layer = engine.layers[idx]
                val active = idx == engine.activeLayerIndex
                val rowCard = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    background = pill(context, card, if (active) accent else stroke, 12f)
                    setPadding(dp(context, 10), dp(context, 8), dp(context, 10), dp(context, 8))
                }
                val top = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                val thumbView = ImageView(context).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setBackgroundColor(Color.parseColor(if (isDarkTheme) "#1C1E26" else "#E2E8F0"))
                    engine.renderLayerThumbnail(idx, 96)?.let { setImageBitmap(it) }
                    setOnClickListener { engine.selectLayer(idx); refreshInPlace() }
                }
                top.addView(thumbView, LinearLayout.LayoutParams(dp(context, 48), dp(context, 48)).apply { marginEnd = dp(context, 8) })

                val metaCol = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                metaCol.addView(TextView(context).apply {
                    text = layer.name + (if (layer.locked) " [LOCK]" else "") + (if (layer.alphaLock) " [ALPHA]" else "")
                    textSize = 13f; typeface = Typeface.DEFAULT_BOLD; setTextColor(if (active) accent else fg)
                    setOnClickListener {
                        val (rd, rRoot) = makeModal(context, isDarkTheme, registerDialog)
                        val et = EditText(context).apply { setText(layer.name); setTextColor(fg) }
                        rRoot.addView(et)
                        rRoot.addView(Button(context).apply {
                            text = "Rename"; isAllCaps = false; setTextColor(Color.WHITE); background = pill(context, accent, accent, 8f)
                            setOnClickListener { engine.renameLayer(idx, et.text.toString()); rd.dismiss(); refreshInPlace() }
                        })
                        rd.show()
                    }
                })
                metaCol.addView(TextView(context).apply {
                    text = "${layer.blendMode.label} · ${layer.opacity * 100 / 255}%"
                    textSize = 10.5f; typeface = Typeface.MONOSPACE; setTextColor(muted)
                })
                top.addView(metaCol)

                fun smallChip(lbl: String, activeFlag: Boolean = false, click: () -> Unit): Button = Button(context).apply {
                    text = lbl; isAllCaps = false; textSize = 10f
                    setTextColor(if (activeFlag) Color.WHITE else fg)
                    background = pill(context, if (activeFlag) accent else bg, if (activeFlag) accent else stroke, 6f)
                    setPadding(dp(context, 6), 0, dp(context, 6), 0)
                    setOnClickListener { click() }
                }
                top.addView(smallChip(if (layer.visible) "Eye ON" else "Eye OFF", layer.visible) {
                    engine.toggleLayerVisibility(idx); onCanvasInvalidated(); refreshInPlace()
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 32)).apply { marginEnd = dp(context, 4) })
                top.addView(smallChip("Use", active) {
                    engine.selectLayer(idx); refreshInPlace()
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 32)))
                rowCard.addView(top)

                // Opacity slider
                rowCard.addView(SeekBar(context).apply {
                    max = 255; progress = layer.opacity
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(sb: SeekBar?, p: Int, f: Boolean) {
                            if (f) { engine.setLayerOpacity(idx, p); onCanvasInvalidated() }
                        }
                        override fun onStartTrackingTouch(sb: SeekBar?) {}
                        override fun onStopTrackingTouch(sb: SeekBar?) { refreshInPlace() }
                    })
                })

                // Action rows
                val row1 = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
                val actInner = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                val actions = listOf(
                    Triple(layer.blendMode.label, false) {
                        val modes = SketchEngine.LayerBlendMode.values()
                        engine.setLayerBlendMode(idx, modes[(layer.blendMode.ordinal + 1) % modes.size])
                        onCanvasInvalidated(); refreshInPlace()
                    },
                    Triple("α-Lock", layer.alphaLock) { engine.toggleLayerAlphaLock(idx); refreshInPlace() },
                    Triple("Lock", layer.locked) { engine.toggleLayerLocked(idx); refreshInPlace() },
                    Triple("↑", false) { engine.moveLayer(idx, 1); onCanvasInvalidated(); refreshInPlace() },
                    Triple("↓", false) { engine.moveLayer(idx, -1); onCanvasInvalidated(); refreshInPlace() },
                    Triple("Dup", false) { engine.duplicateLayer(idx); onCanvasInvalidated(); refreshInPlace() },
                    Triple("Merge", false) { engine.mergeDown(idx); onCanvasInvalidated(); refreshInPlace() },
                    Triple("FlipH", false) { engine.flipLayer(idx, true); onCanvasInvalidated(); refreshInPlace() },
                    Triple("FlipV", false) { engine.flipLayer(idx, false); onCanvasInvalidated(); refreshInPlace() },
                    Triple("Adjust", false) { showAdjustmentsDialog(idx) },
                    Triple("Clear", false) {
                        engine.selectLayer(idx); engine.clearActiveLayer(); onCanvasInvalidated(); refreshInPlace()
                    },
                    Triple("Del", false) {
                        if (engine.layers.size <= 1) return@Triple
                        if (engine.isLayerEmpty(idx)) {
                            engine.deleteLayer(idx); onCanvasInvalidated(); refreshInPlace()
                        } else {
                            val (cd, cRoot) = makeModal(context, isDarkTheme, registerDialog)
                            cRoot.addView(TextView(context).apply { text = "Delete non-empty layer '${layer.name}'?"; textSize = 13f; setTextColor(fg); setPadding(0, 0, 0, dp(context, 8)) })
                            cRoot.addView(Button(context).apply {
                                text = "Delete Layer"; isAllCaps = false; setTextColor(Color.WHITE); background = pill(context, Color.parseColor("#EF4444"), Color.parseColor("#EF4444"), 8f)
                                setOnClickListener { engine.deleteLayer(idx); cd.dismiss(); onCanvasInvalidated(); refreshInPlace() }
                            })
                            cd.show()
                        }
                    }
                )
                actions.forEach { (lbl, isOn, fn) ->
                    actInner.addView(smallChip(lbl, isOn, fn), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 30)).apply { marginEnd = dp(context, 4) })
                }
                row1.addView(actInner)
                rowCard.addView(row1)
                listHost.addView(rowCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(context, 8) })
            }
            scroll.post { scroll.scrollTo(0, savedY) }
        }

        refreshInPlace()
        d.show()
    }

    // ------------------------------------------------------------------
    // 3. 3x3 ANCHOR RESIZE / CROP SHEET
    // ------------------------------------------------------------------

    fun showResizeDialog(
        context: Context,
        engine: SketchEngine,
        memoryManager: SketchMemoryManager,
        isDarkTheme: Boolean,
        onApplied: () -> Unit,
        registerDialog: (Dialog) -> Unit
    ) {
        val (d, root) = makeModal(context, isDarkTheme, registerDialog)
        val fg = Color.parseColor(if (isDarkTheme) "#F8FAFC" else "#0F172A")
        val muted = Color.parseColor(if (isDarkTheme) "#94A3B8" else "#475569")
        val card = Color.parseColor(if (isDarkTheme) "#14161D" else "#F8FAFC")
        val stroke = Color.parseColor(if (isDarkTheme) "#262D40" else "#CBD5E1")
        val accent = Color.parseColor(if (isDarkTheme) "#06B6D4" else "#0891B2")

        root.addView(TextView(context).apply { text = "Resize / Crop Canvas"; textSize = 15.5f; typeface = Typeface.DEFAULT_BOLD; setTextColor(fg); setPadding(0, 0, 0, dp(context, 6)) })

        val wEt = EditText(context).apply { setText(engine.canvasWidth.toString()); hint = "Width"; setTextColor(fg); background = pill(context, card, stroke, 8f); setPadding(dp(context, 8), dp(context, 6), dp(context, 8), dp(context, 6)) }
        val hEt = EditText(context).apply { setText(engine.canvasHeight.toString()); hint = "Height"; setTextColor(fg); background = pill(context, card, stroke, 8f); setPadding(dp(context, 8), dp(context, 6), dp(context, 8), dp(context, 6)) }
        val lockAspectCb = CheckBox(context).apply { text = "Lock aspect ratio"; isChecked = false; setTextColor(fg); textSize = 12f }
        val scaleCb = CheckBox(context).apply { text = "Scale artwork (unchecked = Crop / Pad)"; isChecked = false; setTextColor(fg); textSize = 12f }
        val smoothCb = CheckBox(context).apply { text = "Smoothing (anti-alias)"; isChecked = true; setTextColor(fg); textSize = 12f }
        val summaryTv = TextView(context).apply { typeface = Typeface.MONOSPACE; textSize = 11f; setTextColor(accent) }
        var anchor = SketchBrushEngine.Anchor.CENTER

        // Preset strip
        val preScroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
        val preRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(
            "1:1" to Pair(engine.canvasWidth, engine.canvasWidth),
            "4:5" to Pair(1080, 1350),
            "9:16" to Pair(1080, 1920),
            "16:9" to Pair(1920, 1080),
            "2048²" to Pair(2048, 2048),
            "Pixel 64²" to Pair(64, 64),
            "Pixel 128²" to Pair(128, 128)
        ).forEach { (lbl, sz) ->
            preRow.addView(Button(context).apply {
                text = lbl; isAllCaps = false; textSize = 10.5f; setTextColor(fg); background = pill(context, card, stroke, 8f)
                setOnClickListener {
                    wEt.setText(sz.first.toString()); hEt.setText(sz.second.toString())
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 32)).apply { marginEnd = dp(context, 4) })
        }
        preScroll.addView(preRow)
        root.addView(preScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(context, 6) })

        val whRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        whRow.addView(wEt, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(context, 6) })
        whRow.addView(hEt, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(whRow)
        root.addView(lockAspectCb); root.addView(scaleCb); root.addView(smoothCb)

        // 3x3 Visual Anchor Grid
        val anchorGrid = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(context, 4), 0, dp(context, 6)) }
        val anchorRows = listOf(
            listOf(SketchBrushEngine.Anchor.TOP_LEFT to "↖", SketchBrushEngine.Anchor.TOP_CENTER to "↑", SketchBrushEngine.Anchor.TOP_RIGHT to "↗"),
            listOf(SketchBrushEngine.Anchor.CENTER_LEFT to "←", SketchBrushEngine.Anchor.CENTER to "◉", SketchBrushEngine.Anchor.CENTER_RIGHT to "→"),
            listOf(SketchBrushEngine.Anchor.BOTTOM_LEFT to "↙", SketchBrushEngine.Anchor.BOTTOM_CENTER to "↓", SketchBrushEngine.Anchor.BOTTOM_RIGHT to "↘")
        )
        fun refreshGridAndSummary() {
            val rw = (wEt.text.toString().toIntOrNull() ?: engine.canvasWidth).coerceIn(8, 4096)
            val rh = (hEt.text.toString().toIntOrNull() ?: engine.canvasHeight).coerceIn(8, 4096)
            val res = SketchBrushEngine.computeResizePlacement(engine.canvasWidth, engine.canvasHeight, rw, rh, anchor, lockAspectCb.isChecked, scaleCb.isChecked)
            val curRam = SketchMemoryBudget.estimateOraBytes(engine.canvasWidth, engine.canvasHeight, engine.layers.size)
            val newRam = SketchMemoryBudget.estimateOraBytes(res.newWidth, res.newHeight, engine.layers.size)
            summaryTv.text = "${res.summary}\nRAM: ${SketchMemoryBudget.formatBytes(curRam)} -> ${SketchMemoryBudget.formatBytes(newRam)}"

            anchorGrid.removeAllViews()
            anchorRows.forEach { rowItems ->
                val r = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                rowItems.forEach { (anc, sym) ->
                    val sel = anchor == anc
                    r.addView(Button(context).apply {
                        text = sym; textSize = 14f; setTextColor(if (sel) Color.WHITE else fg)
                        background = pill(context, if (sel) accent else card, if (sel) accent else stroke, 8f)
                        setOnClickListener { anchor = anc; refreshGridAndSummary() }
                    }, LinearLayout.LayoutParams(0, dp(context, 36), 1f).apply { setMargins(dp(context, 2), dp(context, 2), dp(context, 2), dp(context, 2)) })
                }
                anchorGrid.addView(r)
            }
        }
        val tw = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { refreshGridAndSummary() }
        }
        wEt.addTextChangedListener(tw); hEt.addTextChangedListener(tw)
        lockAspectCb.setOnCheckedChangeListener { _, _ -> refreshGridAndSummary() }
        scaleCb.setOnCheckedChangeListener { _, _ -> refreshGridAndSummary() }

        root.addView(TextView(context).apply { text = "Crop / Extend Anchor"; textSize = 11f; setTextColor(muted) })
        root.addView(anchorGrid)
        root.addView(summaryTv)
        refreshGridAndSummary()

        root.addView(Button(context).apply {
            text = "Apply Resize"; isAllCaps = false; textSize = 12.5f; setTextColor(Color.WHITE)
            background = pill(context, accent, accent, 8f)
            setOnClickListener {
                val rw = (wEt.text.toString().toIntOrNull() ?: engine.canvasWidth).coerceIn(8, 4096)
                val rh = (hEt.text.toString().toIntOrNull() ?: engine.canvasHeight).coerceIn(8, 4096)
                val snap = memoryManager.snapshot()
                if (!SketchMemoryBudget.canAllocateCanvas(rw, rh, engine.layers.size, snap.heapFreeBytes + snap.layerBytes)) {
                    Toast.makeText(context, "Dimensions exceed safe device RAM budget", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val res = engine.resizeCanvas(rw, rh, anchor, lockAspectCb.isChecked, scaleCb.isChecked, smoothCb.isChecked)
                Toast.makeText(context, res.summary, Toast.LENGTH_SHORT).show()
                d.dismiss(); onApplied()
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(context, 8) })
        d.show()
    }

    // ------------------------------------------------------------------
    // 4. EXPORT & INTEROP SHEET
    // ------------------------------------------------------------------

    fun showExportDialog(
        context: Context,
        engine: SketchEngine,
        isDarkTheme: Boolean,
        activeProjectName: String,
        duressDecoy: Boolean,
        onExportRaster: (asJpeg: Boolean, transparentPng: Boolean, jpegQuality: Int, pixelScale: Int, cropToSelection: Boolean) -> Unit,
        onExportPdf: () -> Unit,
        onExportOra: () -> Unit,
        onImportOra: () -> Unit,
        onExportZip: (includeHistory: Boolean) -> Unit,
        onExportBatchZip: () -> Unit,
        onImportZip: () -> Unit,
        onShareGeneric: () -> Unit,
        onSendToFerriteChat: () -> Unit,
        registerDialog: (Dialog) -> Unit
    ) {
        val (d, root) = makeModal(context, isDarkTheme, registerDialog)
        val fg = Color.parseColor(if (isDarkTheme) "#F8FAFC" else "#0F172A")
        val muted = Color.parseColor(if (isDarkTheme) "#94A3B8" else "#475569")
        val card = Color.parseColor(if (isDarkTheme) "#14161D" else "#F8FAFC")
        val stroke = Color.parseColor(if (isDarkTheme) "#262D40" else "#CBD5E1")
        val accent = Color.parseColor(if (isDarkTheme) "#06B6D4" else "#0891B2")

        root.addView(TextView(context).apply { text = "Export & Interop · $activeProjectName"; textSize = 15.5f; typeface = Typeface.DEFAULT_BOLD; setTextColor(fg); setPadding(0, 0, 0, dp(context, 6)) })
        val scroll = ScrollView(context)
        val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 410)))

        var jpegQ = 92
        var pxScale = if (engine.pixelArtMode) 4 else 1
        val transparentCb = CheckBox(context).apply { text = "PNG Transparent Background"; isChecked = false; setTextColor(fg); textSize = 12f }
        val cropCb = CheckBox(context).apply {
            text = "Crop Fragment to Active Selection Bounds"
            isEnabled = engine.selection != null
            isChecked = false; setTextColor(if (isEnabled) fg else muted); textSize = 12f
        }
        val histZipCb = CheckBox(context).apply { text = "Include Undo History (history.fsh) in .zip"; isChecked = true; setTextColor(fg); textSize = 12f }
        val qTv = TextView(context).apply { text = "JPEG Quality: 92%"; textSize = 11f; typeface = Typeface.MONOSPACE; setTextColor(muted) }
        val qSeek = SeekBar(context).apply {
            max = 60; progress = 52
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, f: Boolean) { jpegQ = 40 + p; qTv.text = "JPEG Quality: $jpegQ%" }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        val scTv = TextView(context).apply { text = "Pixel-Art Upscale: ${pxScale}x"; textSize = 11f; typeface = Typeface.MONOSPACE; setTextColor(muted) }
        val scRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(1, 2, 4, 8).forEach { sc ->
            scRow.addView(Button(context).apply {
                text = "${sc}x"; isAllCaps = false; textSize = 11f; setTextColor(fg); background = pill(context, card, stroke, 8f)
                setOnClickListener { pxScale = sc; scTv.text = "Pixel-Art Upscale: ${pxScale}x" }
            }, LinearLayout.LayoutParams(0, dp(context, 32), 1f).apply { marginEnd = dp(context, 4) })
        }

        body.addView(transparentCb); body.addView(cropCb); body.addView(qTv); body.addView(qSeek)
        body.addView(scTv); body.addView(scRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(context, 8) })

        fun addBtn(label: String, highlighted: Boolean = false, click: () -> Unit) {
            body.addView(Button(context).apply {
                text = label; isAllCaps = false; textSize = 12f; gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setTextColor(if (highlighted) Color.WHITE else fg)
                background = pill(context, if (highlighted) accent else card, if (highlighted) accent else stroke, 9f)
                setPadding(dp(context, 12), dp(context, 8), dp(context, 12), dp(context, 8))
                setOnClickListener { d.dismiss(); click() }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(context, 5) })
        }

        addBtn("Save / Export PNG Image") { onExportRaster(false, transparentCb.isChecked, jpegQ, pxScale, cropCb.isChecked) }
        addBtn("Save / Export JPEG Image (solid bg composite)") { onExportRaster(true, false, jpegQ, pxScale, cropCb.isChecked) }
        addBtn("Share Image (System Share Sheet)") { onShareGeneric() }
        if (BuildConfig.IS_FULL_EDITION && !duressDecoy) {
            addBtn("Send to Ferrite Chat (OCR / Vision)", highlighted = true) { onSendToFerriteChat() }
        }
        body.addView(histZipCb)
        addBtn("Export Project Archive (.zip)") { onExportZip(histZipCb.isChecked) }
        addBtn("Import Project Archive (.zip)") { onImportZip() }
        addBtn("Export Batch All Projects (.zip)") { onExportBatchZip() }
        addBtn("Export OpenRaster (.ora)") { onExportOra() }
        addBtn("Import OpenRaster (.ora)") { onImportOra() }
        addBtn("Export Single-Page PDF") { onExportPdf() }
        d.show()
    }

    // ------------------------------------------------------------------
    // 5. SPEEDPAINT TIMELAPSE SHEET
    // ------------------------------------------------------------------

    fun showSpeedpaintDialog(
        context: Context,
        engine: SketchEngine,
        worker: ExecutorService,
        isDarkTheme: Boolean,
        cancelHolder: AtomicBoolean,
        onShareVideo: (File) -> Unit,
        registerDialog: (Dialog) -> Unit,
        onShareGif: ((File) -> Unit)? = null
    ) {
        val (d, root) = makeModal(context, isDarkTheme, registerDialog)
        val fg = Color.parseColor(if (isDarkTheme) "#F8FAFC" else "#0F172A")
        val muted = Color.parseColor(if (isDarkTheme) "#94A3B8" else "#475569")
        val card = Color.parseColor(if (isDarkTheme) "#14161D" else "#F8FAFC")
        val stroke = Color.parseColor(if (isDarkTheme) "#262D40" else "#CBD5E1")
        val accent = Color.parseColor(if (isDarkTheme) "#06B6D4" else "#0891B2")

        val count = engine.getSpeedpaintFrameCount()
        root.addView(TextView(context).apply { text = "Speedpaint Timelapse (${count} frames)"; textSize = 15.5f; typeface = Typeface.DEFAULT_BOLD; setTextColor(fg) })

        val framePreview = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER; setBackgroundColor(Color.parseColor("#0A0C12"))
            if (count > 0) engine.decodeSpeedpaintFrame(count - 1)?.let { setImageBitmap(it) }
        }
        val videoView = VideoView(context).apply { visibility = View.GONE }
        val statusTv = TextView(context).apply { text = "Scrub frames or render letterboxed .mp4"; typeface = Typeface.MONOSPACE; textSize = 10.5f; setTextColor(muted) }

        root.addView(framePreview, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 190)).apply { topMargin = dp(context, 6) })
        root.addView(videoView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 190)))
        root.addView(statusTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(context, 4) })

        if (count > 1) {
            root.addView(SeekBar(context).apply {
                max = count - 1; progress = count - 1
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar?, p: Int, f: Boolean) {
                        if (f) {
                            engine.decodeSpeedpaintFrame(p)?.let { framePreview.setImageBitmap(it) }
                            statusTv.text = "Frame ${p + 1} / $count"
                        }
                    }
                    override fun onStartTrackingTouch(s: SeekBar?) {}
                    override fun onStopTrackingTouch(s: SeekBar?) {}
                })
            })
        }

        var targetFps = 24
        var targetLongEdge = 720
        var speedMult = 1
        val optRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(context, 4), 0, dp(context, 6)) }
        val fpsBtn = Button(context).apply { text = "FPS: 24"; isAllCaps = false; textSize = 11f; setTextColor(fg); background = pill(context, card, stroke, 8f) }
        fpsBtn.setOnClickListener { targetFps = when (targetFps) { 24 -> 30; 30 -> 60; else -> 24 }; fpsBtn.text = "FPS: $targetFps" }
        val resBtn = Button(context).apply { text = "Res: 720p"; isAllCaps = false; textSize = 11f; setTextColor(fg); background = pill(context, card, stroke, 8f) }
        resBtn.setOnClickListener { targetLongEdge = if (targetLongEdge == 720) 1080 else 720; resBtn.text = "Res: ${targetLongEdge}p" }
        val spdBtn = Button(context).apply { text = "Speed: 1x"; isAllCaps = false; textSize = 11f; setTextColor(fg); background = pill(context, card, stroke, 8f) }
        spdBtn.setOnClickListener { speedMult = when (speedMult) { 1 -> 2; 2 -> 4; else -> 1 }; spdBtn.text = "Speed: ${speedMult}x" }
        optRow.addView(fpsBtn, LinearLayout.LayoutParams(0, dp(context, 34), 1f).apply { marginEnd = dp(context, 4) })
        optRow.addView(resBtn, LinearLayout.LayoutParams(0, dp(context, 34), 1f).apply { marginEnd = dp(context, 4) })
        optRow.addView(spdBtn, LinearLayout.LayoutParams(0, dp(context, 34), 1f))
        root.addView(optRow)

        val outFile = File(context.cacheDir, "ferrite_timelapse.mp4")
        val actRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val shareBtn = Button(context).apply {
            text = "Share .mp4"; isAllCaps = false; textSize = 11.5f; isEnabled = false; setTextColor(fg); background = pill(context, card, stroke, 8f)
            setOnClickListener { if (outFile.exists()) onShareVideo(outFile) }
        }
        val mainHandler = Handler(Looper.getMainLooper())
        actRow.addView(Button(context).apply {
            text = "Render .mp4"; isAllCaps = false; textSize = 11.5f; setTextColor(Color.WHITE); background = pill(context, accent, accent, 8f)
            setOnClickListener {
                if (count < 2) { Toast.makeText(context, "Draw at least 2 strokes first", Toast.LENGTH_SHORT).show(); return@setOnClickListener }
                cancelHolder.set(false)
                val stepIndices = (0 until count step speedMult).toList()
                val ratio = engine.canvasHeight.toFloat() / engine.canvasWidth.toFloat().coerceAtLeast(1f)
                val w = if (engine.canvasWidth >= engine.canvasHeight) targetLongEdge else (targetLongEdge / ratio).roundToInt()
                val h = if (engine.canvasWidth >= engine.canvasHeight) (targetLongEdge * ratio).roundToInt() else targetLongEdge
                worker.execute {
                    val ok = SketchStorage.exportSpeedpaintMp4(
                        framesProvider = { idx -> engine.decodeSpeedpaintFrame(stepIndices[idx]) },
                        frameCount = stepIndices.size,
                        outFile = outFile,
                        width = w,
                        height = h,
                        fps = targetFps,
                        cancelFlag = cancelHolder
                    ) { cur, tot -> mainHandler.post { statusTv.text = "Encoding $cur / $tot..." } }
                    mainHandler.post {
                        if (ok && outFile.exists()) {
                            statusTv.text = "Ready: ${SketchMemoryBudget.formatBytes(outFile.length())}"
                            framePreview.visibility = View.GONE
                            videoView.visibility = View.VISIBLE
                            videoView.setVideoPath(outFile.absolutePath)
                            videoView.start()
                            shareBtn.isEnabled = true
                        } else {
                            statusTv.text = if (cancelHolder.get()) "Canceled" else "Encoding failed on device"
                        }
                    }
                }
            }
        }, LinearLayout.LayoutParams(0, dp(context, 38), 1f).apply { marginEnd = dp(context, 4) })
        actRow.addView(Button(context).apply {
            text = "Cancel"; isAllCaps = false; textSize = 11.5f; setTextColor(fg); background = pill(context, card, stroke, 8f)
            setOnClickListener { cancelHolder.set(true) }
        }, LinearLayout.LayoutParams(0, dp(context, 38), 1f).apply { marginEnd = dp(context, 4) })
        actRow.addView(shareBtn, LinearLayout.LayoutParams(0, dp(context, 38), 1f))
        root.addView(actRow)
        if (onShareGif != null) {
            val gifFile = File(context.cacheDir, "ferrite_timelapse.gif")
            val gifRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(context, 6), 0, 0) }
            val shareGifBtn = Button(context).apply {
                text = "Share .gif"; isAllCaps = false; textSize = 11.5f; isEnabled = false; setTextColor(fg); background = pill(context, card, stroke, 8f)
                setOnClickListener { if (gifFile.exists()) onShareGif(gifFile) }
            }
            gifRow.addView(Button(context).apply {
                text = "Export Animated .gif"; isAllCaps = false; textSize = 11.5f; setTextColor(fg); background = pill(context, card, accent, 8f)
                setOnClickListener {
                    if (count < 2) { Toast.makeText(context, "Draw at least 2 strokes first", Toast.LENGTH_SHORT).show(); return@setOnClickListener }
                    cancelHolder.set(false)
                    val stepIndices = (0 until count step speedMult).toList()
                    val delayCs = (100 / targetFps.coerceIn(4, 24)).coerceIn(5, 40)
                    worker.execute {
                        val ok = GifTimelapseEncoder.exportSpeedpaintGif(
                            framesProvider = { idx -> engine.decodeSpeedpaintFrame(stepIndices[idx]) },
                            frameCount = stepIndices.size,
                            outFile = gifFile,
                            targetLongEdge = 360,
                            delayCs = delayCs,
                            cancelFlag = cancelHolder
                        ) { cur, tot -> mainHandler.post { statusTv.text = "GIF $cur / $tot..." } }
                        mainHandler.post {
                            if (ok && gifFile.exists()) {
                                statusTv.text = "GIF ready: ${SketchMemoryBudget.formatBytes(gifFile.length())}"
                                shareGifBtn.isEnabled = true
                            } else {
                                statusTv.text = if (cancelHolder.get()) "GIF canceled" else "GIF export failed"
                            }
                        }
                    }
                }
            }, LinearLayout.LayoutParams(0, dp(context, 40), 1.3f).apply { marginEnd = dp(context, 4) })
            gifRow.addView(shareGifBtn, LinearLayout.LayoutParams(0, dp(context, 40), 1f))
            root.addView(gifRow)
        }
        d.show()
    }

    // ------------------------------------------------------------------
    // 6. CUSTOMIZABLE TOOL STRIP SHEET
    // ------------------------------------------------------------------

    data class ToolbarItemConfig(val id: String, val label: String, var visible: Boolean = true, var pinned: Boolean = true)

    fun showCustomizeToolbarDialog(
        context: Context,
        items: MutableList<ToolbarItemConfig>,
        isDarkTheme: Boolean,
        onResetOrder: () -> Unit,
        onChanged: () -> Unit,
        registerDialog: (Dialog) -> Unit
    ) {
        val (d, root) = makeModal(context, isDarkTheme, registerDialog)
        val fg = Color.parseColor(if (isDarkTheme) "#F8FAFC" else "#0F172A")
        val card = Color.parseColor(if (isDarkTheme) "#14161D" else "#F8FAFC")
        val stroke = Color.parseColor(if (isDarkTheme) "#262D40" else "#CBD5E1")
        val accent = Color.parseColor(if (isDarkTheme) "#06B6D4" else "#0891B2")

        val hdr = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        hdr.addView(TextView(context).apply {
            text = "Customize Tool Strip"; textSize = 15.5f; typeface = Typeface.DEFAULT_BOLD; setTextColor(fg)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        hdr.addView(Button(context).apply {
            text = "Reset"; isAllCaps = false; textSize = 11f; setTextColor(fg); background = pill(context, card, stroke, 8f)
            setOnClickListener { onResetOrder(); d.dismiss() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 34)).apply { marginEnd = dp(context, 4) })
        hdr.addView(Button(context).apply {
            text = "Done"; isAllCaps = false; textSize = 11f; setTextColor(Color.WHITE); background = pill(context, accent, accent, 8f)
            setOnClickListener { d.dismiss() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 34)))
        root.addView(hdr)

        val scroll = ScrollView(context)
        val listHost = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(context, 8), 0, 0) }
        scroll.addView(listHost)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 380)))

        lateinit var render: () -> Unit
        render = {
            val sy = scroll.scrollY
            listHost.removeAllViews()
            items.forEachIndexed { idx, item ->
                val r = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                    background = pill(context, card, stroke, 8f); setPadding(dp(context, 8), dp(context, 4), dp(context, 8), dp(context, 4))
                }
                r.addView(TextView(context).apply {
                    text = item.label; textSize = 12f; setTextColor(fg)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                })
                fun chip(t: String, active: Boolean, fn: () -> Unit) = Button(context).apply {
                    text = t; isAllCaps = false; textSize = 10f
                    setTextColor(if (active) Color.WHITE else fg)
                    background = pill(context, if (active) accent else card, if (active) accent else stroke, 6f)
                    setOnClickListener { fn(); onChanged(); render() }
                }
                r.addView(chip(if (item.visible) "Eye ON" else "Hidden", item.visible) { item.visible = !item.visible }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 30)).apply { marginEnd = dp(context, 3) })
                r.addView(chip(if (item.pinned) "Pin" else "Unpin", item.pinned) { item.pinned = !item.pinned }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 30)).apply { marginEnd = dp(context, 3) })
                r.addView(chip("↑", false) { if (idx > 0) { items.removeAt(idx); items.add(idx - 1, item) } }, LinearLayout.LayoutParams(dp(context, 32), dp(context, 30)).apply { marginEnd = dp(context, 2) })
                r.addView(chip("↓", false) { if (idx < items.lastIndex) { items.removeAt(idx); items.add(idx + 1, item) } }, LinearLayout.LayoutParams(dp(context, 32), dp(context, 30)))
                listHost.addView(r, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(context, 4) })
            }
            scroll.post { scroll.scrollTo(0, sy) }
        }
        render()
        d.show()
    }
}
