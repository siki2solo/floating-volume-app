package com.example.floatingvolume

import android.app.Activity
import android.app.Dialog
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import kotlin.math.roundToInt

object PlacementPreviewSheet {

    data class OverlapAssessment(
        val isSafe: Boolean,
        val summary: String,
        val recommendedYPct: Int
    )

    fun evaluatePlacementSafety(
        edgeLeft: Boolean,
        yPercent: Int,
        heightDp: Int,
        navMode3Button: Boolean,
        screenHeightDp: Float,
        statusTopDp: Float,
        navBottomDp: Float
    ): OverlapAssessment {
        val effectiveStatusDp = statusTopDp.coerceAtLeast(24f)
        val effectiveNavDp = if (navMode3Button) navBottomDp.coerceAtLeast(48f) else navBottomDp.coerceAtLeast(24f)
        val maxTopDp = (screenHeightDp - heightDp).coerceAtLeast(0f)
        val topDp = (yPercent.coerceIn(0, 100) / 100f) * maxTopDp
        val bottomDp = topDp + heightDp

        val hitsTop = topDp < effectiveStatusDp + 4f
        val hitsBottom = bottomDp > (screenHeightDp - effectiveNavDp - 4f)
        val inBackGestureBand = !navMode3Button && topDp > (screenHeightDp * 0.38f) && bottomDp < (screenHeightDp - effectiveNavDp - 12f)

        val safeMinPct = if (maxTopDp > 0f) (((effectiveStatusDp + 8f) / maxTopDp) * 100f).roundToInt().coerceIn(8, 85) else 25
        val safeMaxPct = if (maxTopDp > 0f) ((((screenHeightDp - effectiveNavDp - heightDp - 8f) / maxTopDp) * 100f)).roundToInt().coerceIn(safeMinPct, 90) else 65
        val recommendedPct = ((safeMinPct + safeMaxPct) / 2).coerceIn(14, 72)

        return when {
            hitsTop -> OverlapAssessment(
                isSafe = false,
                summary = "⚠ Overlaps top status bar / camera cutout zone",
                recommendedYPct = recommendedPct
            )
            hitsBottom -> OverlapAssessment(
                isSafe = false,
                summary = if (navMode3Button) {
                    "⚠ Overlaps 3-button bottom navigation bar"
                } else {
                    "⚠ Overlaps bottom gesture pill area"
                },
                recommendedYPct = recommendedPct
            )
            inBackGestureBand -> OverlapAssessment(
                isSafe = true,
                summary = "✓ Clear of top/bottom bars · Shares edge band with system Back swipe (${if (edgeLeft) "Left" else "Right"})",
                recommendedYPct = (safeMinPct + 4).coerceIn(12, 34)
            )
            else -> OverlapAssessment(
                isSafe = true,
                summary = "✓ Clear of status bar, nav bar, and back-swipe hotspots",
                recommendedYPct = yPercent
            )
        }
    }

    fun showPlacementPreview(
        activity: Activity,
        prefs: SharedPreferences,
        isDark: Boolean,
        safeTopPx: Int,
        safeBottomPx: Int,
        onApplied: () -> Unit
    ): Dialog? {
        if (activity.isFinishing || activity.isDestroyed) return null
        val dm = activity.resources.displayMetrics
        val d = dm.density
        fun dp(v: Int): Int = (v * d + 0.5f).toInt()

        val cardBg = Color.parseColor(if (isDark) "#0E0E12" else "#FFFFFF")
        val subBg = Color.parseColor(if (isDark) "#16161D" else "#F1F5F9")
        val strokeColor = Color.parseColor(if (isDark) "#1E1E26" else "#CBD5E1")
        val primaryText = Color.parseColor(if (isDark) "#F2F2F5" else "#0F172A")
        val secondaryText = Color.parseColor(if (isDark) "#8A8A98" else "#475569")
        val accentColor = Color.parseColor(if (isDark) "#00E5FF" else "#0284C7")
        val okBg = Color.parseColor(if (isDark) "#0F291E" else "#ECFDF5")
        val okText = Color.parseColor(if (isDark) "#34D399" else "#047857")
        val warnBg = Color.parseColor(if (isDark) "#291D0F" else "#FFFBEB")
        val warnText = Color.parseColor(if (isDark) "#FBBF24" else "#B45309")

        val screenW = dm.widthPixels.coerceAtLeast(360)
        val screenH = dm.heightPixels.coerceAtLeast(640)
        val screenHDp = screenH / d
        val statusTopDp = (safeTopPx / d).coerceIn(24f, 56f)
        val navBottomDp = (safeBottomPx / d).coerceIn(20f, 64f)

        val curPosX = prefs.getInt(FloatingVolumeService.KEY_POS_X_PORTRAIT, screenW)
        val curPosY = prefs.getInt(FloatingVolumeService.KEY_POS_Y_PORTRAIT, (screenH * 0.38f).toInt())
        val widthDp = prefs.getInt(FloatingVolumeService.KEY_WIDTH_DP, FloatingVolumeService.DEFAULT_WIDTH_DP).coerceIn(12, 48)
        val heightDp = prefs.getInt(FloatingVolumeService.KEY_HEIGHT_DP, FloatingVolumeService.DEFAULT_HEIGHT_DP).coerceIn(48, 180)
        val opacityPct = prefs.getInt(FloatingVolumeService.KEY_TRANSPARENCY_PCT, FloatingVolumeService.DEFAULT_TRANSPARENCY_PCT).coerceIn(20, 100)
        val handleColor = prefs.getInt(FloatingVolumeService.KEY_OVERLAY_COLOR, FloatingVolumeService.DEFAULT_COLOR)

        var edgeLeft = curPosX < screenW / 2
        val maxY = (screenH - dp(heightDp)).coerceAtLeast(1)
        var yPercent = ((curPosY.toFloat() / maxY) * 100f).roundToInt().coerceIn(0, 100)
        var sampleMode = 0 // 0=Home, 1=Video, 2=Chat
        var navMode3Button = false

        val dialog = Dialog(activity)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(16))
            background = GradientDrawable().apply {
                setColor(cardBg)
                setStroke(dp(1), strokeColor)
                val r = dp(20).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
        }

        // Header
        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(activity).apply {
            text = "Overlay Placement Preview"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(primaryText)
        })
        titleCol.addView(TextView(activity).apply {
            text = "Test over sample apps and check status/nav-bar overlap before enabling"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(secondaryText)
        })
        headerRow.addView(titleCol)
        headerRow.addView(TextView(activity).apply {
            text = "✕"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(secondaryText)
            gravity = Gravity.CENTER
            minWidth = dp(40)
            minHeight = dp(40)
            setOnClickListener { dialog.dismiss() }
        })
        root.addView(headerRow)

        // Sample Screen Selector
        val sampleRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        val samplePills = mutableListOf<TextView>()
        val sampleLabels = listOf("Home Screen", "Full Video", "Chat + Keys")

        // Nav + Edge row
        val configRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        val pillLeft = TextView(activity)
        val pillRight = TextView(activity)
        val pillGesture = TextView(activity)
        val pillThreeBtn = TextView(activity)

        // Scaled Phone Preview Canvas
        val previewWidthPx = dp(188)
        val previewHeightPx = dp(336)
        val scale = previewHeightPx.toFloat() / screenH.toFloat()

        val phoneFrame = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(previewWidthPx, previewHeightPx).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(10)
            }
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0B1120"))
                cornerRadius = dp(18).toFloat()
                setStroke(dp(2), Color.parseColor(if (isDark) "#2D3748" else "#94A3B8"))
            }
            clipToOutline = true
        }

        val mockBackdropHost = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        phoneFrame.addView(mockBackdropHost)

        // Top status bar danger overlay
        val statusH = (dp(statusTopDp.roundToInt()) * scale).roundToInt().coerceIn(dp(12), dp(26))
        val statusBarZone = TextView(activity).apply {
            text = "9:41        5G 🔋"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f)
            setTextColor(Color.parseColor("#CBD5E1"))
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#44EF4444"))
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, statusH, Gravity.TOP)
        }
        phoneFrame.addView(statusBarZone)

        // Bottom navigation bar danger overlay
        val navBarZone = TextView(activity).apply {
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTextColor(Color.parseColor("#E2E8F0"))
            setBackgroundColor(Color.parseColor("#55EF4444"))
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(16), Gravity.BOTTOM)
        }
        phoneFrame.addView(navBarZone)

        // Preview Floating Handle
        val scaledHandleW = (dp(widthDp) * scale).roundToInt().coerceIn(dp(8), dp(26))
        val scaledHandleH = (dp(heightDp) * scale).roundToInt().coerceIn(dp(26), dp(92))
        val handleView = View(activity).apply {
            alpha = (opacityPct / 100f).coerceIn(0.25f, 1f)
            layoutParams = FrameLayout.LayoutParams(scaledHandleW, scaledHandleH)
        }
        phoneFrame.addView(handleView)

        val tvOverlapBanner = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val btnNudgeSafe = TextView(activity).apply {
            text = "Nudge to Safe Zone"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(accentColor)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(6)
                gravity = Gravity.END
            }
            background = GradientDrawable().apply {
                setColor(subBg)
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), accentColor)
            }
        }

        val tvHeightReadout = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setTextColor(secondaryText)
        }
        val seekHeightPct = SeekBar(activity).apply {
            max = 100
            progress = yPercent
            progressTintList = ColorStateList.valueOf(accentColor)
            thumbTintList = ColorStateList.valueOf(accentColor)
        }

        fun styleSmallPill(tv: TextView, selected: Boolean) {
            tv.gravity = Gravity.CENTER
            tv.minHeight = dp(34)
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            tv.setTypeface(null, Typeface.BOLD)
            tv.setTextColor(if (selected) Color.parseColor("#041218") else primaryText)
            tv.background = GradientDrawable().apply {
                cornerRadius = dp(9).toFloat()
                setColor(if (selected) accentColor else subBg)
                setStroke(dp(1), if (selected) accentColor else strokeColor)
            }
        }

        fun renderSampleBackdrop() {
            mockBackdropHost.removeAllViews()
            when (sampleMode) {
                0 -> { // Home Screen
                    mockBackdropHost.setBackgroundColor(Color.parseColor("#0F172A"))
                    mockBackdropHost.setPadding(dp(14), statusH + dp(14), dp(14), dp(28))
                    mockBackdropHost.addView(View(activity).apply {
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(20)).apply { bottomMargin = dp(18) }
                        background = GradientDrawable().apply { setColor(Color.parseColor("#1E293B")); cornerRadius = dp(10).toFloat() }
                    })
                    repeat(3) {
                        val row = LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(14) }
                        }
                        repeat(4) { idx ->
                            row.addView(View(activity).apply {
                                layoutParams = LinearLayout.LayoutParams(0, dp(24), 1f).apply {
                                    if (idx < 3) marginEnd = dp(10)
                                }
                                background = GradientDrawable().apply { setColor(Color.parseColor("#334155")); cornerRadius = dp(7).toFloat() }
                            })
                        }
                        mockBackdropHost.addView(row)
                    }
                }
                1 -> { // Fullscreen Video
                    mockBackdropHost.setBackgroundColor(Color.parseColor("#000000"))
                    mockBackdropHost.setPadding(dp(10), statusH + dp(34), dp(10), dp(24))
                    mockBackdropHost.addView(TextView(activity).apply {
                        text = "▶ 16:9 Video Frame"
                        gravity = Gravity.CENTER
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                        setTextColor(Color.parseColor("#94A3B8"))
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(112))
                        background = GradientDrawable().apply { setColor(Color.parseColor("#111827")); cornerRadius = dp(8).toFloat() }
                    })
                    mockBackdropHost.addView(View(activity).apply {
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4)).apply { topMargin = dp(12) }
                        background = GradientDrawable().apply { setColor(accentColor); cornerRadius = dp(2).toFloat() }
                    })
                }
                else -> { // Chat & Keyboard
                    mockBackdropHost.setBackgroundColor(Color.parseColor("#0B1120"))
                    mockBackdropHost.setPadding(dp(10), statusH + dp(12), dp(10), dp(20))
                    mockBackdropHost.addView(TextView(activity).apply {
                        text = "Hey, check volume"
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
                        setTextColor(Color.WHITE)
                        setPadding(dp(8), dp(6), dp(8), dp(6))
                        layoutParams = LinearLayout.LayoutParams(dp(110), ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) }
                        background = GradientDrawable().apply { setColor(Color.parseColor("#1E293B")); cornerRadius = dp(8).toFloat() }
                    })
                    mockBackdropHost.addView(View(activity).apply {
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
                    })
                    mockBackdropHost.addView(TextView(activity).apply {
                        text = "Q W E R T Y U I O P\nA S D F G H J K L"
                        gravity = Gravity.CENTER
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f)
                        setTextColor(Color.parseColor("#94A3B8"))
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(105))
                        background = GradientDrawable().apply { setColor(Color.parseColor("#1E293B")); cornerRadius = dp(6).toFloat() }
                    })
                }
            }
        }

        fun updatePreviewUi() {
            samplePills.forEachIndexed { idx, tv -> styleSmallPill(tv, idx == sampleMode) }
            styleSmallPill(pillLeft, edgeLeft)
            styleSmallPill(pillRight, !edgeLeft)
            styleSmallPill(pillGesture, !navMode3Button)
            styleSmallPill(pillThreeBtn, navMode3Button)

            val navH = if (navMode3Button) dp(26) else dp(14)
            navBarZone.layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, navH, Gravity.BOTTOM)
            navBarZone.text = if (navMode3Button) "Back  ·  Home  ·  Recents" else "Gesture pill"

            val maxPreviewTop = (previewHeightPx - scaledHandleH).coerceAtLeast(1)
            val topPx = ((yPercent / 100f) * maxPreviewTop).roundToInt().coerceIn(0, maxPreviewTop)
            val hLp = FrameLayout.LayoutParams(scaledHandleW, scaledHandleH).apply {
                gravity = (if (edgeLeft) Gravity.START else Gravity.END) or Gravity.TOP
                topMargin = topPx
            }
            handleView.layoutParams = hLp
            val r = dp(6).toFloat()
            handleView.background = GradientDrawable().apply {
                setColor(handleColor)
                setStroke(dp(1), Color.WHITE)
                cornerRadii = if (edgeLeft) {
                    floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
                } else {
                    floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r)
                }
            }

            val assessment = evaluatePlacementSafety(
                edgeLeft = edgeLeft,
                yPercent = yPercent,
                heightDp = heightDp,
                navMode3Button = navMode3Button,
                screenHeightDp = screenHDp,
                statusTopDp = statusTopDp,
                navBottomDp = navBottomDp
            )
            tvOverlapBanner.text = assessment.summary
            tvOverlapBanner.setTextColor(if (assessment.isSafe) okText else warnText)
            tvOverlapBanner.background = GradientDrawable().apply {
                setColor(if (assessment.isSafe) okBg else warnBg)
                cornerRadius = dp(10).toFloat()
            }
            btnNudgeSafe.visibility = if (!assessment.isSafe || yPercent != assessment.recommendedYPct) View.VISIBLE else View.GONE
            btnNudgeSafe.setOnClickListener {
                yPercent = assessment.recommendedYPct
                seekHeightPct.progress = yPercent
                updatePreviewUi()
            }

            tvHeightReadout.text = "${if (edgeLeft) "Left" else "Right"} · Y ${yPercent}% · ${widthDp}×${heightDp}dp"
            renderSampleBackdrop()
        }

        // Touch drag vertically inside phone preview frame
        phoneFrame.setOnTouchListener { _, ev ->
            if (ev.actionMasked == MotionEvent.ACTION_DOWN || ev.actionMasked == MotionEvent.ACTION_MOVE) {
                val maxPreviewTop = (previewHeightPx - scaledHandleH).coerceAtLeast(1)
                val targetTop = (ev.y - scaledHandleH / 2f).coerceIn(0f, maxPreviewTop.toFloat())
                yPercent = ((targetTop / maxPreviewTop) * 100f).roundToInt().coerceIn(0, 100)
                if (ev.x < previewWidthPx / 2f) edgeLeft = true else edgeLeft = false
                seekHeightPct.progress = yPercent
                updatePreviewUi()
                true
            } else {
                false
            }
        }

        sampleLabels.forEachIndexed { idx, label ->
            val tv = TextView(activity).apply {
                text = label
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < sampleLabels.lastIndex) marginEnd = dp(6)
                }
                setOnClickListener {
                    sampleMode = idx
                    updatePreviewUi()
                }
            }
            samplePills.add(tv)
            sampleRow.addView(tv)
        }
        root.addView(sampleRow)

        pillLeft.apply {
            text = "Left"
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) }
            setOnClickListener { edgeLeft = true; updatePreviewUi() }
        }
        pillRight.apply {
            text = "Right"
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) }
            setOnClickListener { edgeLeft = false; updatePreviewUi() }
        }
        pillGesture.apply {
            text = "Gesture Nav"
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f).apply { marginEnd = dp(4) }
            setOnClickListener { navMode3Button = false; updatePreviewUi() }
        }
        pillThreeBtn.apply {
            text = "3-Btn Nav"
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.1f)
            setOnClickListener { navMode3Button = true; updatePreviewUi() }
        }
        configRow.addView(pillLeft)
        configRow.addView(pillRight)
        configRow.addView(pillGesture)
        configRow.addView(pillThreeBtn)
        root.addView(configRow)

        root.addView(phoneFrame)
        root.addView(tvOverlapBanner)
        root.addView(btnNudgeSafe)

        val sliderHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        sliderHeader.addView(TextView(activity).apply {
            text = "Vertical Height (Drag phone or slide)"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(primaryText)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        sliderHeader.addView(tvHeightReadout)
        root.addView(sliderHeader)

        seekHeightPct.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (fromUser) {
                    yPercent = p.coerceIn(0, 100)
                    updatePreviewUi()
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) = Unit
            override fun onStopTrackingTouch(sb: SeekBar?) = Unit
        })
        root.addView(seekHeightPct)

        root.addView(Button(activity).apply {
            text = "Apply Safe Placement"
            isAllCaps = false
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#041218"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
            background = GradientDrawable().apply {
                setColor(accentColor)
                cornerRadius = dp(12).toFloat()
            }
            setOnClickListener {
                val targetX = if (edgeLeft) 0 else (screenW - dp(widthDp)).coerceAtLeast(0)
                val targetY = ((yPercent / 100f) * maxY).roundToInt().coerceIn(0, maxY)
                prefs.edit()
                    .putInt(FloatingVolumeService.KEY_POS_X_PORTRAIT, targetX)
                    .putInt(FloatingVolumeService.KEY_POS_Y_PORTRAIT, targetY)
                    .putBoolean(FloatingVolumeService.KEY_AVOID_SAFE_ZONES, true)
                    .apply()
                onApplied()
                Toast.makeText(activity, "Placement saved (${if (edgeLeft) "Left" else "Right"} · ${yPercent}%)", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
        })

        updatePreviewUi()

        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        runCatching { dialog.show() }
        return dialog
    }
}
