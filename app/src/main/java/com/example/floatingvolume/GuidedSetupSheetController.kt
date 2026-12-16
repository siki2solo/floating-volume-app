package com.example.floatingvolume

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

class GuidedSetupSheetController(
    private val activity: Activity,
    private val prefs: SharedPreferences,
    private val isDarkThemeProvider: () -> Boolean,
    private val isAccessibilityEnabled: () -> Boolean,
    private val onFixOverlay: () -> Unit,
    private val onFixNotifications: () -> Unit,
    private val onFixBatteryOpt: () -> Unit,
    private val onFixWriteSettings: () -> Unit,
    private val onFixAccessibility: () -> Unit,
    private val onStartAndTestFloatingControl: () -> Unit,
    private val onPreviewPlacement: () -> Unit = {}
) {
    companion object {
        const val KEY_GUIDED_SETUP_COMPLETED = "guided_setup_completed"
        const val KEY_GUIDED_SETUP_DISMISSED = "guided_setup_dismissed"
    }

    private var setupDialog: Dialog? = null
    private var ruleDialog: Dialog? = null
    private var stepListHost: LinearLayout? = null
    private var progressTextView: TextView? = null
    private var progressBarFillView: View? = null
    private var progressBarTrackView: View? = null
    private var testControlBtn: Button? = null

    private val isDark: Boolean get() = isDarkThemeProvider()

    fun maybeShowOnFirstRun() {
        if (activity.isFinishing || activity.isDestroyed) return
        val completed = prefs.getBoolean(KEY_GUIDED_SETUP_COMPLETED, false)
        val dismissed = prefs.getBoolean(KEY_GUIDED_SETUP_DISMISSED, false)
        if (completed || dismissed) return
        val hasOverlay = Settings.canDrawOverlays(activity)
        // Auto-skip first-run sheet for returning users who already granted Overlay permission
        if (hasOverlay) {
            prefs.edit().putBoolean(KEY_GUIDED_SETUP_COMPLETED, true).apply()
            return
        }
        showSetupSheet(isFirstRun = true)
    }

    fun refreshIfShowing() {
        if (setupDialog?.isShowing == true) {
            renderSetupSteps()
        }
    }

    fun showSetupSheet(isFirstRun: Boolean = false) {
        if (activity.isFinishing || activity.isDestroyed) return
        dismissSetupSheet()

        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val dark = isDark

        val cardBg = Color.parseColor(if (dark) "#0E0E12" else "#FFFFFF")
        val cardBorder = Color.parseColor(if (dark) "#1F1F29" else "#E2E8F0")
        val primaryText = Color.parseColor(if (dark) "#F5F7FA" else "#0F172A")
        val secondaryText = Color.parseColor(if (dark) "#9CA3AF" else "#475569")

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(20))
            background = GradientDrawable().apply {
                setColor(cardBg)
                cornerRadii = floatArrayOf(
                    dp(20).toFloat(), dp(20).toFloat(),
                    dp(20).toFloat(), dp(20).toFloat(),
                    0f, 0f, 0f, 0f
                )
                setStroke(dp(1), cardBorder)
            }
        }
        val baseBottom = dp(20)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val navBar = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            v.setPadding(dp(20), dp(16), dp(20), baseBottom + navBar)
            insets
        }

        // Handle indicator
        root.addView(View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(12)
            }
            background = GradientDrawable().apply {
                setColor(Color.parseColor(if (dark) "#2E2E3A" else "#CBD5E1"))
                cornerRadius = dp(2).toFloat()
            }
        })

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val headerCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        headerCol.addView(TextView(activity).apply {
            text = if (isFirstRun) "Welcome · Quick Setup" else "Guided Setup & Permission Check"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(primaryText)
        })
        headerCol.addView(TextView(activity).apply {
            text = "Only Display Over Apps & Notifications are required. AI models and extras are optional."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(secondaryText)
            setPadding(0, dp(3), 0, 0)
        })
        headerRow.addView(headerCol)
        val closeBtn = TextView(activity).apply {
            text = "✕"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(secondaryText)
            gravity = Gravity.CENTER
            minWidth = dp(48)
            minHeight = dp(48)
            contentDescription = "Dismiss guided setup"
            setOnClickListener {
                if (isFirstRun) {
                    prefs.edit().putBoolean(KEY_GUIDED_SETUP_DISMISSED, true).apply()
                }
                dismissSetupSheet()
            }
        }
        headerRow.addView(closeBtn)
        root.addView(headerRow)

        val progressTv = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setTextColor(Color.parseColor(if (dark) "#00E5FF" else "#0284C7"))
            setPadding(0, dp(10), 0, dp(6))
        }
        progressTextView = progressTv
        root.addView(progressTv)

        // Visual setup progress bar (X / 5 steps)
        val progressTrack = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(8)
            ).apply { bottomMargin = dp(10) }
            background = GradientDrawable().apply {
                setColor(Color.parseColor(if (dark) "#1B1B24" else "#E2E8F0"))
                cornerRadius = dp(99).toFloat()
            }
        }
        val progressFill = View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0f)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#00E5FF"))
                cornerRadius = dp(99).toFloat()
            }
        }
        val progressSpacer = View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        }
        progressTrack.addView(progressFill)
        progressTrack.addView(progressSpacer)
        progressBarTrackView = progressTrack
        progressBarFillView = progressFill
        root.addView(progressTrack)

        val maxScrollH = (activity.resources.displayMetrics.heightPixels * 0.46f).toInt().coerceAtLeast(dp(230))
        val scroll = ScrollView(activity).apply {
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxScrollH)
        }
        val listHost = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        stepListHost = listHost
        scroll.addView(listHost)
        root.addView(scroll)

        val btnPreviewPlacement = Button(activity).apply {
            text = "Preview Placement & Check Overlap"
            isAllCaps = false
            minHeight = dp(44)
            minimumHeight = dp(44)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(primaryText)
            background = GradientDrawable().apply {
                setColor(Color.parseColor(if (dark) "#16161D" else "#F1F5F9"))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), cardBorder)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(12)
            }
            setOnClickListener {
                onPreviewPlacement()
            }
        }
        root.addView(btnPreviewPlacement)

        // Primary CTA: Start & Test Floating Control
        val btnTest = Button(activity).apply {
            isAllCaps = false
            minHeight = dp(50)
            minimumHeight = dp(50)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
            }
            setOnClickListener {
                if (!Settings.canDrawOverlays(activity)) {
                    Toast.makeText(
                        activity,
                        "Cannot test floating control: Display Over Other Apps is not granted. Enable Step 1 in Settings next.",
                        Toast.LENGTH_LONG
                    ).show()
                    onFixOverlay()
                    return@setOnClickListener
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) {
                    Toast.makeText(
                        activity,
                        "Notifications are currently blocked, so Android may kill the overlay. Allow Step 2 Notifications next.",
                        Toast.LENGTH_LONG
                    ).show()
                    onFixNotifications()
                    return@setOnClickListener
                }
                prefs.edit()
                    .putBoolean(KEY_GUIDED_SETUP_COMPLETED, true)
                    .putBoolean(KEY_GUIDED_SETUP_DISMISSED, true)
                    .apply()
                dismissSetupSheet()
                onStartAndTestFloatingControl()
            }
        }
        testControlBtn = btnTest
        root.addView(btnTest)

        val skipBtn = TextView(activity).apply {
            text = if (isFirstRun) "Skip for now (you can re-open Setup anytime)" else "Done"
            gravity = Gravity.CENTER
            minHeight = dp(40)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(secondaryText)
            setPadding(0, dp(8), 0, 0)
            setOnClickListener {
                if (isFirstRun) {
                    prefs.edit().putBoolean(KEY_GUIDED_SETUP_DISMISSED, true).apply()
                }
                dismissSetupSheet()
            }
        }
        root.addView(skipBtn)

        renderSetupSteps()

        dialog.setContentView(root)
        dialog.setOnDismissListener {
            if (setupDialog == dialog) {
                setupDialog = null
                stepListHost = null
                progressTextView = null
                progressBarFillView = null
                progressBarTrackView = null
                testControlBtn = null
            }
        }
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        setupDialog = dialog
        runCatching { dialog.show() }
    }

    private data class SetupStepItem(
        val stepNum: Int,
        val title: String,
        val tierTag: String,
        val whyText: String,
        val howText: String,
        val granted: Boolean,
        val ctaLabel: String,
        val onFix: () -> Unit
    )

    private fun renderSetupSteps() {
        val host = stepListHost ?: return
        host.removeAllViews()

        val dark = isDark
        val subBg = Color.parseColor(if (dark) "#16161D" else "#F8FAFC")
        val subBorder = Color.parseColor(if (dark) "#242430" else "#E2E8F0")
        val primaryText = Color.parseColor(if (dark) "#F2F2F5" else "#0F172A")
        val secondaryText = Color.parseColor(if (dark) "#9CA3AF" else "#475569")

        val overlayOk = Settings.canDrawOverlays(activity)
        val notifOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else true
        val pm = activity.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val batteryOk = pm?.isIgnoringBatteryOptimizations(activity.packageName) == true
        val writeOk = Settings.System.canWrite(activity)
        val a11yOk = isAccessibilityEnabled()

        val steps = listOf(
            SetupStepItem(
                stepNum = 1,
                title = "Display Over Other Apps",
                tierTag = "REQUIRED",
                whyText = "Why: Lets the floating edge handle and volume panel stay reachable over any app.",
                howText = "How: Tap Grant → find Ferrite → toggle 'Allow display over other apps'.",
                granted = overlayOk,
                ctaLabel = "Grant",
                onFix = onFixOverlay
            ),
            SetupStepItem(
                stepNum = 2,
                title = "Notifications",
                tierTag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) "REQUIRED" else "AUTO-GRANTED",
                whyText = "Why: Keeps the floating service alive reliably and adds quick controls in the shade.",
                howText = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    "How: Tap Allow on the prompt (if previously denied, Notification Settings will open)."
                } else {
                    "How: Automatically enabled on Android 12 and below."
                },
                granted = notifOk,
                ctaLabel = "Allow",
                onFix = onFixNotifications
            ),
            SetupStepItem(
                stepNum = 3,
                title = "Unrestricted Battery",
                tierTag = "RECOMMENDED",
                whyText = "Why: Prevents Android/MIUI/Samsung from silently stopping the floating control after screen lock.",
                howText = "How: Tap Fix → select 'Allow' or 'No restrictions' / 'Unrestricted'.",
                granted = batteryOk,
                ctaLabel = "Fix",
                onFix = onFixBatteryOpt
            ),
            SetupStepItem(
                stepNum = 4,
                title = "Modify System Settings",
                tierTag = "OPTIONAL · BRIGHTNESS",
                whyText = "Why: Only needed if you want to adjust screen brightness from the floating panel.",
                howText = "How: Tap Allow → toggle 'Allow modifying system settings'.",
                granted = writeOk,
                ctaLabel = "Allow",
                onFix = onFixWriteSettings
            ),
            SetupStepItem(
                stepNum = 5,
                title = "Accessibility Service",
                tierTag = "OPTIONAL · APP RULES",
                whyText = "Reads ONLY foreground app package name for Per-App Rules & quick shortcuts. Never reads passwords, keystrokes, or sends data off-device.",
                howText = "How: Tap Enable to review privacy details → Installed Apps → Ferrite. On Android 13–16, if greyed out: App Info → ⋮ → 'Allow restricted settings'.",
                granted = a11yOk,
                ctaLabel = "Enable",
                onFix = onFixAccessibility
            )
        )

        val setupProgress = VolumeRulesAndStateEvaluator.evaluateGuidedSetupProgress(
            overlayGranted = overlayOk,
            notificationsGranted = notifOk,
            batteryUnrestricted = batteryOk,
            writeSettingsGranted = writeOk,
            accessibilityEnabled = a11yOk,
            notificationsRequired = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        )
        val requiredReady = setupProgress.requiredReady
        val reqDone = setupProgress.requiredDone
        val readyCount = setupProgress.readyCount
        val pct = setupProgress.percent
        progressTextView?.text = if (requiredReady) {
            "Setup Progress: $readyCount / ${steps.size} (${pct}%) · Required Ready ✓"
        } else {
            "Setup Progress: $readyCount / ${steps.size} (${pct}%) · Required: $reqDone / 2"
        }

        // Update horizontal progress bar fill weight
        (progressBarTrackView as? LinearLayout)?.let { track ->
            if (track.childCount >= 2) {
                val fillFraction = (readyCount.toFloat() / steps.size.toFloat()).coerceIn(0f, 1f)
                val fillView = track.getChildAt(0)
                val spacerView = track.getChildAt(1)
                fillView.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, fillFraction)
                spacerView.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, (1f - fillFraction).coerceAtLeast(0f))
                fillView.background = GradientDrawable().apply {
                    setColor(Color.parseColor(if (requiredReady) "#00E5FF" else "#3B82F6"))
                    cornerRadius = dp(99).toFloat()
                }
            }
        }

        steps.forEach { item ->
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = GradientDrawable().apply {
                    setColor(subBg)
                    cornerRadius = dp(14).toFloat()
                    setStroke(dp(1), if (item.granted) Color.parseColor(if (dark) "#134E4A" else "#A7F3D0") else subBorder)
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
                setOnClickListener {
                    if (!item.granted) item.onFix()
                }
            }

            val textCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(10)
                }
            }
            val titleRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            titleRow.addView(TextView(activity).apply {
                text = "${item.stepNum}. ${item.title}"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTypeface(null, Typeface.BOLD)
                setTextColor(primaryText)
            })
            titleRow.addView(TextView(activity).apply {
                text = "  ${item.tierTag}"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
                setTypeface(null, Typeface.BOLD)
                setTextColor(
                    when {
                        item.tierTag == "REQUIRED" -> Color.parseColor(if (dark) "#38BDF8" else "#0284C7")
                        item.tierTag == "AUTO-GRANTED" -> Color.parseColor(if (dark) "#10B981" else "#059669")
                        item.tierTag == "RECOMMENDED" -> Color.parseColor("#F59E0B")
                        else -> secondaryText
                    }
                )
            })
            textCol.addView(titleRow)
            textCol.addView(TextView(activity).apply {
                text = item.whyText
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setTextColor(secondaryText)
                setPadding(0, dp(3), 0, 0)
            })
            if (!item.granted) {
                textCol.addView(TextView(activity).apply {
                    text = item.howText
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    setTextColor(Color.parseColor(if (dark) "#7DD3FC" else "#0369A1"))
                    setPadding(0, dp(3), 0, 0)
                })
            }
            card.addView(textCol)

            val pill = TextView(activity).apply {
                text = if (item.granted) "✓ Ready" else item.ctaLabel
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                minWidth = dp(64)
                minHeight = dp(34)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                val pillFill = when {
                    item.granted && dark -> "#064E3B"
                    item.granted -> "#ECFDF5"
                    item.tierTag == "REQUIRED" -> "#2563EB"
                    dark -> "#1E293B"
                    else -> "#E2E8F0"
                }
                val pillStroke = when {
                    item.granted -> "#10B981"
                    item.tierTag == "REQUIRED" -> "#3B82F6"
                    dark -> "#334155"
                    else -> "#CBD5E1"
                }
                val pillText = when {
                    item.granted && dark -> "#6EE7B7"
                    item.granted -> "#047857"
                    item.tierTag == "REQUIRED" -> "#FFFFFF"
                    dark -> "#E2E8F0"
                    else -> "#0F172A"
                }
                setTextColor(Color.parseColor(pillText))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(pillFill))
                    cornerRadius = dp(10).toFloat()
                    setStroke(dp(1), Color.parseColor(pillStroke))
                }
                setOnClickListener {
                    if (item.granted) {
                        Toast.makeText(activity, "${item.title} is already enabled", Toast.LENGTH_SHORT).show()
                    } else {
                        item.onFix()
                    }
                }
            }
            card.addView(pill)
            host.addView(card)
        }

        testControlBtn?.apply {
            if (requiredReady) {
                text = "▶  Start & Test Floating Control"
                setTextColor(Color.parseColor("#041218"))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#00E5FF"))
                    cornerRadius = dp(12).toFloat()
                }
            } else {
                text = "Grant Required Permissions to Test Control"
                setTextColor(Color.WHITE)
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(if (dark) "#1E293B" else "#64748B"))
                    cornerRadius = dp(12).toFloat()
                }
            }
        }
    }

    /**
     * Explains rule precedence clearly and highlights which automation rule is currently winning.
     */
    fun showRulePrecedenceSheet(
        quietActive: Boolean,
        activeAppLabel: String,
        activeBtName: String,
        headphonesActive: Boolean,
        manualOverride: Boolean,
        protectedHidden: Boolean,
        canUndoVolume: Boolean,
        undoLabel: String,
        onUndoVolume: () -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        dismissRuleSheet()

        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val dark = isDark
        val cardBg = Color.parseColor(if (dark) "#0E0E12" else "#FFFFFF")
        val cardBorder = Color.parseColor(if (dark) "#1F1F29" else "#E2E8F0")
        val subBg = Color.parseColor(if (dark) "#16161D" else "#F8FAFC")
        val subBorder = Color.parseColor(if (dark) "#242430" else "#E2E8F0")
        val primaryText = Color.parseColor(if (dark) "#F5F7FA" else "#0F172A")
        val secondaryText = Color.parseColor(if (dark) "#9CA3AF" else "#475569")

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(20))
            background = GradientDrawable().apply {
                setColor(cardBg)
                cornerRadii = floatArrayOf(
                    dp(20).toFloat(), dp(20).toFloat(),
                    dp(20).toFloat(), dp(20).toFloat(),
                    0f, 0f, 0f, 0f
                )
                setStroke(dp(1), cardBorder)
            }
        }
        val baseBottom = dp(20)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val navBar = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            v.setPadding(dp(20), dp(16), dp(20), baseBottom + navBar)
            insets
        }

        root.addView(View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(12)
            }
            background = GradientDrawable().apply {
                setColor(Color.parseColor(if (dark) "#2E2E3A" else "#CBD5E1"))
                cornerRadius = dp(2).toFloat()
            }
        })

        root.addView(TextView(activity).apply {
            text = "Automation Priority · Which Rule Wins"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(primaryText)
        })
        root.addView(TextView(activity).apply {
            text = "When multiple rules overlap, the highest-priority rule below takes control automatically."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(secondaryText)
            setPadding(0, dp(3), 0, dp(12))
        })

        val winnerIndex = when {
            protectedHidden -> 0
            manualOverride -> 1
            quietActive -> 2
            activeAppLabel.isNotBlank() -> 3
            activeBtName.isNotBlank() -> 4
            headphonesActive -> 5
            else -> 6
        }

        data class RuleRow(val rank: String, val name: String, val detail: String, val isWinner: Boolean)
        val rows = listOf(
            RuleRow("0", "Protected System App Pause", "Auto-hides overlay inside Play Store, Permission prompts & Settings.", winnerIndex == 0),
            RuleRow("1", "Manual Override", "Your last manual preset tap stays active until app or audio device changes.", winnerIndex == 1),
            RuleRow("2", "Quiet Hours Schedule", "Overrides Per-App and Bluetooth rules during your scheduled quiet window.", winnerIndex == 2),
            RuleRow("3", "Per-App Volume Rule", if (activeAppLabel.isNotBlank()) "Active app: $activeAppLabel (overrides Bluetooth & Speaker)" else "Matches the foreground app (beats Bluetooth & Speaker rules).", winnerIndex == 3),
            RuleRow("4", "Bluetooth Device Profile", if (activeBtName.isNotBlank()) "Connected BT profile: $activeBtName (overrides generic Headphones)" else "Applies target volume & EQ for a specific paired Bluetooth device.", winnerIndex == 4),
            RuleRow("5", "Headphones / Speaker Auto-Switch", "Fallback audio-output rule when no specific BT device or App rule matches.", winnerIndex == 5),
            RuleRow("6", "Default / Custom Preset", "Used when no automatic rule is active.", winnerIndex == 6)
        )

        rows.forEach { row ->
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(8), dp(12), dp(8))
                background = GradientDrawable().apply {
                    setColor(if (row.isWinner) Color.parseColor(if (dark) "#0E222B" else "#ECFEFF") else subBg)
                    cornerRadius = dp(12).toFloat()
                    setStroke(dp(1), if (row.isWinner) Color.parseColor("#00E5FF") else subBorder)
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            }
            val col = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            col.addView(TextView(activity).apply {
                text = "#${row.rank}  ${row.name}"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTypeface(null, Typeface.BOLD)
                setTextColor(if (row.isWinner) Color.parseColor(if (dark) "#00E5FF" else "#0E7490") else primaryText)
            })
            col.addView(TextView(activity).apply {
                text = row.detail
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(secondaryText)
                setPadding(0, dp(2), 0, 0)
            })
            card.addView(col)
            if (row.isWinner) {
                card.addView(TextView(activity).apply {
                    text = "ACTIVE"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor("#041218"))
                    setPadding(dp(8), dp(4), dp(8), dp(4))
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#00E5FF"))
                        cornerRadius = dp(8).toFloat()
                    }
                })
            }
            root.addView(card)
        }

        if (canUndoVolume) {
            root.addView(Button(activity).apply {
                text = "↩  $undoLabel"
                isAllCaps = false
                minHeight = dp(46)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(if (dark) "#FCD34D" else "#B45309"))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(if (dark) "#241908" else "#FFFBEB"))
                    cornerRadius = dp(12).toFloat()
                    setStroke(dp(1), Color.parseColor("#F59E0B"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
                setOnClickListener {
                    dismissRuleSheet()
                    onUndoVolume()
                }
            })
        }

        root.addView(Button(activity).apply {
            text = "Close"
            isAllCaps = false
            minHeight = dp(46)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(primaryText)
            background = GradientDrawable().apply {
                setColor(subBg)
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), subBorder)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            setOnClickListener { dismissRuleSheet() }
        })

        dialog.setContentView(root)
        dialog.setOnDismissListener { if (ruleDialog == dialog) ruleDialog = null }
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        ruleDialog = dialog
        runCatching { dialog.show() }
    }

    fun dismissSetupSheet() {
        runCatching { setupDialog?.dismiss() }
        setupDialog = null
        stepListHost = null
        progressTextView = null
        testControlBtn = null
    }

    fun dismissRuleSheet() {
        runCatching { ruleDialog?.dismiss() }
        ruleDialog = null
    }

    fun detach() {
        dismissSetupSheet()
        dismissRuleSheet()
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), activity.resources.displayMetrics).toInt()
}
