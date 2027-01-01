package com.example.floatingvolume.sketch

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ComposeShader
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * Full studio HSV + RGB + Hex + Harmonies + Recent + Editable Custom Swatches color picker.
 */
class SketchColorPickerView(
    context: Context,
    initialColor: Int,
    private val backgroundColorRef: Int,
    private val recentSwatches: MutableList<Int>,
    private val customSwatches: MutableList<Int>,
    private val isDarkTheme: Boolean,
    private val onSwapWithBg: (() -> Unit)? = null,
    private val onColorSelected: (Int) -> Unit
) : LinearLayout(context) {

    private var currentColor: Int = initialColor
    private val hsv = FloatArray(3).apply {
        val solid = if (Color.alpha(initialColor) == 0) Color.WHITE else initialColor
        Color.colorToHSV(solid, this)
    }
    private var alphaVal: Int = if (Color.alpha(initialColor) == 0) 255 else Color.alpha(initialColor)
    private var suppressSync = false

    private val svSquare = SvSquareView(context)
    private val beforeSwatch = View(context)
    private val afterSwatch = View(context)
    private val hexEt = EditText(context)
    private lateinit var hueSeek: SeekBar
    private lateinit var alphaSeek: SeekBar
    private lateinit var rSeek: SeekBar
    private lateinit var gSeek: SeekBar
    private lateinit var bSeek: SeekBar
    private val harmoniesRow = LinearLayout(context).apply { orientation = HORIZONTAL }
    private val recentRow = LinearLayout(context).apply { orientation = HORIZONTAL }
    private val customRow = LinearLayout(context).apply { orientation = HORIZONTAL }
    private lateinit var rgbValTv: TextView

    init {
        orientation = VERTICAL
        val fg = Color.parseColor(if (isDarkTheme) "#F8FAFC" else "#0F172A")
        val muted = Color.parseColor(if (isDarkTheme) "#94A3B8" else "#475569")
        val card = Color.parseColor(if (isDarkTheme) "#14161D" else "#F1F5F9")
        val stroke = Color.parseColor(if (isDarkTheme) "#262D40" else "#CBD5E1")

        // Top row: Before / After swatch + Hex + Swap BG button
        val topRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(8))
        }
        beforeSwatch.background = swatchBg(initialColor, stroke)
        afterSwatch.background = swatchBg(currentColor, Color.parseColor("#06B6D4"))
        topRow.addView(beforeSwatch, LayoutParams(dp(38), dp(36)).apply { marginEnd = dp(4) })
        topRow.addView(afterSwatch, LayoutParams(dp(38), dp(36)).apply { marginEnd = dp(8) })

        hexEt.apply {
            setText(String.format(java.util.Locale.ROOT, "#%08X", currentColor))
            typeface = Typeface.MONOSPACE
            textSize = 12.5f
            setTextColor(fg)
            background = pillBg(card, stroke, 8f)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    if (suppressSync) return
                    val txt = s?.toString()?.trim() ?: return
                    if (txt.matches(Regex("^#[0-9A-Fa-f]{6}([0-9A-Fa-f]{2})?$"))) {
                        runCatching { Color.parseColor(txt) }.getOrNull()?.let { parsed ->
                            applyArgbFromExternal(parsed, updateHex = false)
                        }
                    }
                }
            })
        }
        topRow.addView(hexEt, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })

        val swapBtn = Button(context).apply {
            text = "Swap BG"
            isAllCaps = false
            textSize = 11f
            setTextColor(fg)
            background = pillBg(card, stroke, 8f)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener { onSwapWithBg?.invoke() }
        }
        topRow.addView(swapBtn, LayoutParams(LayoutParams.WRAP_CONTENT, dp(36)))
        addView(topRow)

        // Interactive Saturation-Value square
        addView(svSquare, LayoutParams(LayoutParams.MATCH_PARENT, dp(164)).apply { bottomMargin = dp(8) })

        // Hue & Alpha sliders
        addView(labelTv("Hue", muted))
        hueSeek = SeekBar(context).apply {
            max = 360
            progress = hsv[0].roundToInt().coerceIn(0, 360)
            setOnSeekBarChangeListener(simpleSeek { p ->
                if (!suppressSync) { hsv[0] = p.toFloat(); updateFromHsv(updateHex = true) }
            })
        }
        addView(hueSeek)

        addView(labelTv("Opacity (Alpha)", muted))
        alphaSeek = SeekBar(context).apply {
            max = 255
            progress = alphaVal
            setOnSeekBarChangeListener(simpleSeek { p ->
                if (!suppressSync) { alphaVal = p; updateFromHsv(updateHex = true) }
            })
        }
        addView(alphaSeek)

        // RGB sliders
        rgbValTv = labelTv("", muted)
        addView(rgbValTv)
        rSeek = SeekBar(context).apply { max = 255; setOnSeekBarChangeListener(simpleSeek { if (!suppressSync) updateFromRgb() }) }
        gSeek = SeekBar(context).apply { max = 255; setOnSeekBarChangeListener(simpleSeek { if (!suppressSync) updateFromRgb() }) }
        bSeek = SeekBar(context).apply { max = 255; setOnSeekBarChangeListener(simpleSeek { if (!suppressSync) updateFromRgb() }) }
        addView(rSeek); addView(gSeek); addView(bSeek)

        // Harmonies
        addView(labelTv("Harmonies (Complementary · Analogous · Triadic)", muted))
        addView(harmoniesRow, LayoutParams(LayoutParams.MATCH_PARENT, dp(34)).apply { topMargin = dp(2); bottomMargin = dp(6) })

        // Recent
        addView(labelTv("Recent Colors", muted))
        addView(recentRow, LayoutParams(LayoutParams.MATCH_PARENT, dp(30)).apply { topMargin = dp(2); bottomMargin = dp(6) })

        // Saved Custom Palette Slots
        val customHdr = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        customHdr.addView(labelTv("Saved Swatches (long-press to remove)", muted), LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        customHdr.addView(Button(context).apply {
            text = "+ Save"
            isAllCaps = false
            textSize = 10.5f
            setTextColor(fg)
            background = pillBg(card, Color.parseColor("#06B6D4"), 8f)
            setPadding(dp(8), dp(2), dp(8), dp(2))
            setOnClickListener {
                customSwatches.remove(currentColor)
                customSwatches.add(0, currentColor)
                if (customSwatches.size > 10) customSwatches.removeAt(customSwatches.lastIndex)
                rebuildSwatchRows()
            }
        }, LayoutParams(LayoutParams.WRAP_CONTENT, dp(30)))
        addView(customHdr)
        addView(customRow, LayoutParams(LayoutParams.MATCH_PARENT, dp(32)).apply { topMargin = dp(4) })

        syncAllControls(updateHex = true)
    }

    fun getSelectedColor(): Int = currentColor

    private fun applyArgbFromExternal(argb: Int, updateHex: Boolean) {
        currentColor = argb
        alphaVal = Color.alpha(argb).let { if (it == 0 && Color.red(argb) == 0 && Color.green(argb) == 0 && Color.blue(argb) == 0) 0 else it }
        Color.colorToHSV(argb, hsv)
        syncAllControls(updateHex)
        onColorSelected(currentColor)
    }

    private fun updateFromHsv(updateHex: Boolean) {
        currentColor = Color.HSVToColor(alphaVal.coerceIn(0, 255), hsv)
        syncAllControls(updateHex)
        onColorSelected(currentColor)
    }

    private fun updateFromRgb() {
        currentColor = Color.argb(alphaVal.coerceIn(0, 255), rSeek.progress, gSeek.progress, bSeek.progress)
        Color.colorToHSV(currentColor, hsv)
        syncAllControls(updateHex = true)
        onColorSelected(currentColor)
    }

    private fun syncAllControls(updateHex: Boolean) {
        suppressSync = true
        svSquare.hueDeg = hsv[0]
        svSquare.sat = hsv[1]
        svSquare.value = hsv[2]
        svSquare.invalidate()

        hueSeek.progress = hsv[0].roundToInt().coerceIn(0, 360)
        alphaSeek.progress = alphaVal.coerceIn(0, 255)
        rSeek.progress = Color.red(currentColor)
        gSeek.progress = Color.green(currentColor)
        bSeek.progress = Color.blue(currentColor)
        rgbValTv.text = "RGB(${Color.red(currentColor)}, ${Color.green(currentColor)}, ${Color.blue(currentColor)}) · H:${hsv[0].roundToInt()}° S:${(hsv[1] * 100).roundToInt()}% V:${(hsv[2] * 100).roundToInt()}%"
        afterSwatch.background = swatchBg(currentColor, Color.parseColor("#06B6D4"))
        if (updateHex) {
            hexEt.setText(String.format(java.util.Locale.ROOT, "#%08X", currentColor))
        }
        rebuildHarmonies()
        rebuildSwatchRows()
        suppressSync = false
    }

    private fun rebuildHarmonies() {
        harmoniesRow.removeAllViews()
        val offsets = listOf(180f, -30f, 30f, 120f, 240f)
        offsets.forEach { off ->
            val h = ((hsv[0] + off) % 360f + 360f) % 360f
            val col = Color.HSVToColor(alphaVal.coerceIn(40, 255), floatArrayOf(h, hsv[1].coerceAtLeast(0.35f), hsv[2].coerceAtLeast(0.35f)))
            harmoniesRow.addView(makeSwatchTile(col) {
                applyArgbFromExternal(col, updateHex = true)
            })
        }
    }

    private fun rebuildSwatchRows() {
        recentRow.removeAllViews()
        recentSwatches.take(10).forEach { c ->
            recentRow.addView(makeSwatchTile(c) { applyArgbFromExternal(c, updateHex = true) })
        }
        customRow.removeAllViews()
        if (customSwatches.isEmpty()) {
            customRow.addView(labelTv("Tap + Save to pin swatches", Color.parseColor("#64748B")))
        } else {
            customSwatches.take(10).forEach { c ->
                val v = makeSwatchTile(c) { applyArgbFromExternal(c, updateHex = true) }
                v.setOnLongClickListener {
                    customSwatches.remove(c)
                    rebuildSwatchRows()
                    true
                }
                customRow.addView(v)
            }
        }
    }

    private fun makeSwatchTile(col: Int, onTap: () -> Unit): View = View(context).apply {
        background = swatchBg(col, Color.parseColor(if (isDarkTheme) "#334155" else "#94A3B8"))
        layoutParams = LayoutParams(0, LayoutParams.MATCH_PARENT, 1f).apply { setMargins(dp(2), 0, dp(2), 0) }
        setOnClickListener { onTap() }
    }

    private fun swatchBg(col: Int, strokeCol: Int): GradientDrawable = GradientDrawable().apply {
        setColor(if (Color.alpha(col) == 0) Color.TRANSPARENT else col)
        setStroke(dp(1).coerceAtLeast(2), strokeCol)
        cornerRadius = 6f * resources.displayMetrics.density
    }

    private fun pillBg(fill: Int, stroke: Int, rDp: Float): GradientDrawable = GradientDrawable().apply {
        setColor(fill); setStroke(dp(1).coerceAtLeast(1), stroke); cornerRadius = rDp * resources.displayMetrics.density
    }

    private fun labelTv(t: String, color: Int): TextView = TextView(context).apply {
        text = t; textSize = 10.5f; typeface = Typeface.MONOSPACE; setTextColor(color); setPadding(0, dp(4), 0, dp(2))
    }

    private fun simpleSeek(onChange: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) { if (fromUser) onChange(p) }
        override fun onStartTrackingTouch(sb: SeekBar?) {}
        override fun onStopTrackingTouch(sb: SeekBar?) {}
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()

    private inner class SvSquareView(ctx: Context) : View(ctx) {
        var hueDeg: Float = 195f
        var sat: Float = 1f
        var value: Float = 1f
        private val svPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3.5f }
        private var lastW = -1; private var lastH = -1; private var lastHue = -1f

        init {
            setLayerType(LAYER_TYPE_SOFTWARE, null)
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            if (w <= 2f || h <= 2f) return
            if (width != lastW || height != lastH || hueDeg != lastHue) {
                lastW = width; lastH = height; lastHue = hueDeg
                val pureHue = Color.HSVToColor(floatArrayOf(hueDeg, 1f, 1f))
                val satGrad = LinearGradient(0f, 0f, w, 0f, Color.WHITE, pureHue, Shader.TileMode.CLAMP)
                val valGrad = LinearGradient(0f, 0f, 0f, h, Color.WHITE, Color.BLACK, Shader.TileMode.CLAMP)
                svPaint.shader = ComposeShader(satGrad, valGrad, PorterDuff.Mode.MULTIPLY)
            }
            canvas.drawRoundRect(0f, 0f, w, h, 12f, 12f, svPaint)
            val px = (sat.coerceIn(0f, 1f) * w).coerceIn(6f, w - 6f)
            val py = ((1f - value.coerceIn(0f, 1f)) * h).coerceIn(6f, h - 6f)
            ringPaint.color = Color.BLACK; canvas.drawCircle(px, py, 10f, ringPaint)
            ringPaint.color = Color.WHITE; canvas.drawCircle(px, py, 7.5f, ringPaint)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (width <= 0 || height <= 0) return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    hsv[1] = (event.x / width.toFloat()).coerceIn(0f, 1f)
                    hsv[2] = (1f - event.y / height.toFloat()).coerceIn(0f, 1f)
                    updateFromHsv(updateHex = true)
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }
}
