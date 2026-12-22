package com.example.floatingvolume

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Wave 1 Lock Settings Sheet:
 * - Setup Wizard (when Master Lock is unconfigured)
 * - FERRITE Lock tab (method, biometric, scramble, invisible pattern, FLAG_SECURE, timeout,
 *   screen-off auto-lock, Fake Crash w/ owner bypass, Duress Decoy PIN, Attempt Log viewer)
 * - Strictly non-destructive unconfigured decoy view when opened during Duress Decoy Mode.
 * (Protected Apps tab & per-app rule editor ship in Wave 2.)
 */
class LockSettingsSheet(
    private val activity: Activity,
    private val manager: AppLockManager,
    private val isDarkThemeProvider: () -> Boolean,
    private val onPolicyChanged: () -> Unit
) {
    private var dialog: Dialog? = null
    private var activeTabIndex: Int = 0 // 0 = FERRITE Lock, 1 = Protected Apps
    private var appsFilterMode: Int = 0 // 0 = All, 1 = Protected, 2 = Stealth
    private var appsSearchQuery: String = ""

    private fun dp(v: Float): Int = (v * activity.resources.displayMetrics.density + 0.5f).toInt()

    private fun bg(fillHex: String, strokeHex: String?, radiusDp: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * activity.resources.displayMetrics.density
            setColor(Color.parseColor(fillHex))
            if (strokeHex != null) setStroke(dp(1f), Color.parseColor(strokeHex))
        }

    fun show(forceSetupWizard: Boolean = false) {
        dismiss()
        val dark = isDarkThemeProvider()
        val sheetBg = if (dark) "#000000" else "#F8FAFC"
        val cardBg = if (dark) "#0E0E12" else "#FFFFFF"
        val strokeHex = if (dark) "#1E1E26" else "#E2E8F0"
        val textPri = Color.parseColor(if (dark) "#F2F2F5" else "#0F172A")
        val textSec = Color.parseColor(if (dark) "#9CA3AF" else "#64748B")

        val d = Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }
        dialog = d

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = bg(sheetBg, strokeHex, 20f)
            setPadding(dp(16f), dp(14f), dp(16f), dp(16f))
        }

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tvTitle = TextView(activity).apply {
            text = when {
                manager.duressSessionActive -> "App Lock"
                forceSetupWizard || !manager.isConfigured() -> "Set Up App Lock"
                else -> "Lock Settings"
            }
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(textPri)
        }
        val btnClose = Button(activity).apply {
            isAllCaps = false
            text = "Close"
            textSize = 13f
            setTextColor(textSec)
            background = bg(cardBg, strokeHex, 10f)
            minHeight = dp(44f)
            setOnClickListener { d.dismiss() }
        }
        headerRow.addView(tvTitle, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        headerRow.addView(btnClose, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44f)))
        root.addView(headerRow)

        val scroll = ScrollView(activity)
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12f), 0, dp(8f))
        }
        scroll.addView(body)
        root.addView(
            scroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )

        when {
            manager.duressSessionActive -> buildDecoyUnconfiguredView(body, dark, cardBg, strokeHex, textPri, textSec)
            forceSetupWizard || !manager.isConfigured() -> buildSetupWizardBody(body, d, dark, cardBg, strokeHex, textPri, textSec)
            else -> buildSettingsBody(body, d, dark, cardBg, strokeHex, textPri, textSec)
        }

        d.setContentView(root)
        val dm = activity.resources.displayMetrics
        d.window?.setLayout(
            (dm.widthPixels * 0.94f).toInt(),
            (dm.heightPixels * 0.86f).toInt()
        )
        d.show()
    }

    fun dismiss() {
        runCatching { dialog?.dismiss() }
        dialog = null
    }

    /**
     * Strictly non-destructive decoy view shown when Lock Settings is opened during Duress Mode.
     * NEVER calls any write/overwrite/delete method on AppLockManager.
     */
    private fun buildDecoyUnconfiguredView(
        body: LinearLayout,
        dark: Boolean,
        cardBg: String,
        strokeHex: String,
        textPri: Int,
        textSec: Int
    ) {
        val card = makeCard(cardBg, strokeHex)
        card.addView(TextView(activity).apply {
            text = "App Lock is not configured"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(textPri)
        })
        card.addView(TextView(activity).apply {
            text = "Protect this app with a PIN, password, pattern, or device fingerprint."
            textSize = 13f
            setTextColor(textSec)
        }.apply { setPadding(0, dp(6f), 0, dp(12f)) })
        card.addView(Button(activity).apply {
            isAllCaps = false
            text = "Set Up Master Lock"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = bg("#2563EB", "#2563EB", 12f)
            minHeight = dp(48f)
            setOnClickListener {
                Toast.makeText(activity, "Finish device verification first", Toast.LENGTH_SHORT).show()
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48f)))
        body.addView(card)
    }

    private fun buildSetupWizardBody(
        body: LinearLayout,
        d: Dialog,
        dark: Boolean,
        cardBg: String,
        strokeHex: String,
        textPri: Int,
        textSec: Int
    ) {
        var chosenMode = AppLockManager.LockAuthMode.PIN
        var step = 0
        var firstSecret = ""

        val info = TextView(activity).apply {
            text = "Choose how to lock FERRITE. Single-tap the header padlock anytime to lock while keeping floating overlays running."
            textSize = 13f
            setTextColor(textSec)
        }
        body.addView(info, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(12f)
        })

        val modeRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val modeButtons = mutableMapOf<AppLockManager.LockAuthMode, Button>()
        val contentSlot = FrameLayout(activity)

        fun refreshModePills() {
            modeButtons.forEach { (m, btn) ->
                val selected = m == chosenMode
                btn.background = bg(
                    if (selected) "#2563EB" else cardBg,
                    if (selected) "#3B82F6" else strokeHex,
                    10f
                )
                btn.setTextColor(if (selected) Color.WHITE else textPri)
            }
        }

        fun renderStep() {
            contentSlot.removeAllViews()
            val promptTitle = if (step == 0) "Create ${chosenMode.name}" else "Confirm ${chosenMode.name}"
            val card = makeCard(cardBg, strokeHex)
            card.addView(TextView(activity).apply {
                text = promptTitle
                textSize = 15f
                setTypeface(null, Typeface.BOLD)
                setTextColor(textPri)
            })
            val errTv = TextView(activity).apply {
                textSize = 12f
                setTextColor(Color.parseColor("#EF4444"))
                setPadding(0, dp(4f), 0, dp(8f))
            }
            card.addView(errTv)

            val handleCandidate: (String) -> Unit = { raw ->
                val norm = AppLockManager.normalizeSecretInput(raw, chosenMode)
                if (norm == null) {
                    errTv.text = when (chosenMode) {
                        AppLockManager.LockAuthMode.PIN -> "Enter 4–8 digits."
                        AppLockManager.LockAuthMode.PASSWORD -> "Enter at least 4 characters."
                        AppLockManager.LockAuthMode.PATTERN -> "Connect at least 4 dots."
                    }
                } else if (step == 0) {
                    firstSecret = norm
                    step = 1
                    renderStep()
                } else if (norm != firstSecret) {
                    errTv.text = "Does not match. Try again."
                    firstSecret = ""
                    step = 0
                    renderStep()
                } else {
                    errTv.setTextColor(Color.parseColor("#10B981"))
                    errTv.text = "Securing lock (PBKDF2 120k)..."
                    manager.setMasterSecretAsync(norm, chosenMode) { ok ->
                        activity.runOnUiThread {
                            if (ok) {
                                Toast.makeText(activity, "App Lock enabled", Toast.LENGTH_SHORT).show()
                                onPolicyChanged()
                                d.dismiss()
                            } else {
                                errTv.setTextColor(Color.parseColor("#EF4444"))
                                errTv.text = "Could not save lock."
                            }
                        }
                    }
                }
            }

            when (chosenMode) {
                AppLockManager.LockAuthMode.PATTERN -> {
                    val pv = PatternLockView(activity).apply {
                        darkTheme = dark
                        onPatternComplete = { nodes -> handleCandidate(AppLockManager.encodePattern(nodes)) }
                    }
                    card.addView(
                        pv,
                        LinearLayout.LayoutParams(dp(240f), dp(240f)).apply { gravity = Gravity.CENTER_HORIZONTAL }
                    )
                }
                else -> {
                    val isPin = chosenMode == AppLockManager.LockAuthMode.PIN
                    val edit = EditText(activity).apply {
                        hint = if (isPin) "4–8 digit PIN" else "Password (min 4 chars)"
                        setHintTextColor(textSec)
                        setTextColor(textPri)
                        inputType = if (isPin) {
                            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
                        } else {
                            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                        }
                        minHeight = dp(48f)
                        setSingleLine(true)
                    }
                    card.addView(edit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                    card.addView(Button(activity).apply {
                        isAllCaps = false
                        text = if (step == 0) "Continue" else "Save Master Lock"
                        setTextColor(Color.WHITE)
                        setTypeface(null, Typeface.BOLD)
                        background = bg("#2563EB", "#2563EB", 12f)
                        minHeight = dp(48f)
                        setOnClickListener { handleCandidate(edit.text?.toString().orEmpty()) }
                    }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48f)).apply { topMargin = dp(12f) })
                }
            }
            contentSlot.addView(card)
        }

        AppLockManager.LockAuthMode.values().forEachIndexed { idx, mode ->
            val btn = Button(activity).apply {
                isAllCaps = false
                text = mode.name.lowercase(Locale.US).replaceFirstChar { it.uppercase() }
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                minWidth = 0
                minHeight = dp(48f)
                setOnClickListener {
                    chosenMode = mode
                    step = 0
                    firstSecret = ""
                    refreshModePills()
                    renderStep()
                }
            }
            modeButtons[mode] = btn
            modeRow.addView(btn, LinearLayout.LayoutParams(0, dp(48f), 1f).apply {
                if (idx > 0) marginStart = dp(8f)
            })
        }
        refreshModePills()
        body.addView(modeRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(12f)
        })
        body.addView(contentSlot)
        renderStep()
    }

    private fun buildSettingsBody(
        body: LinearLayout,
        d: Dialog,
        dark: Boolean,
        cardBg: String,
        strokeHex: String,
        textPri: Int,
        textSec: Int
    ) {
        if (manager.duressSessionActive) {
            buildDecoyUnconfiguredView(body, dark, cardBg, strokeHex, textPri, textSec)
            return
        }

        // Wave 2 Segmented Tab Bar: FERRITE Lock | Protected Apps
        val tabBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            background = bg(cardBg, strokeHex, 12f)
            setPadding(dp(4f), dp(4f), dp(4f), dp(4f))
        }
        val btnTabFerrite = Button(activity).apply {
            isAllCaps = false
            text = "FERRITE Lock"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            background = bg(if (activeTabIndex == 0) "#2563EB" else cardBg, if (activeTabIndex == 0) "#3B82F6" else null, 9f)
            setTextColor(if (activeTabIndex == 0) Color.WHITE else textSec)
            minHeight = dp(44f)
            setOnClickListener {
                if (activeTabIndex != 0) {
                    activeTabIndex = 0
                    show()
                }
            }
        }
        val btnTabApps = Button(activity).apply {
            isAllCaps = false
            text = "Protected Apps (${manager.getAllRules().count { it.enabled }})"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            background = bg(if (activeTabIndex == 1) "#2563EB" else cardBg, if (activeTabIndex == 1) "#3B82F6" else null, 9f)
            setTextColor(if (activeTabIndex == 1) Color.WHITE else textSec)
            minHeight = dp(44f)
            setOnClickListener {
                if (activeTabIndex != 1) {
                    activeTabIndex = 1
                    show()
                }
            }
        }
        tabBar.addView(btnTabFerrite, LinearLayout.LayoutParams(0, dp(44f), 1f).apply { marginEnd = dp(4f) })
        tabBar.addView(btnTabApps, LinearLayout.LayoutParams(0, dp(44f), 1f))
        body.addView(tabBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(12f)
        })

        if (activeTabIndex == 1) {
            buildProtectedAppsTab(body, dark, cardBg, strokeHex, textPri, textSec)
            return
        }

        val cfg = manager.getConfig()

        // Status card
        val statusCard = makeCard(cardBg, strokeHex)
        statusCard.addView(TextView(activity).apply {
            text = "FERRITE Lock · ${manager.getMasterMode().name}"
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(textPri)
        })
        statusCard.addView(TextView(activity).apply {
            text = "Isolated inside noBackupFilesDir/app_lock/ (excluded from backups, exports & storage cleaner). Per-app shield runs via AccessibilityService."
            textSize = 12f
            setTextColor(textSec)
        }.apply { setPadding(0, dp(4f), 0, dp(10f)) })
        val actRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        actRow.addView(Button(activity).apply {
            isAllCaps = false
            text = "Change Lock"
            textSize = 13f
            setTextColor(Color.WHITE)
            background = bg("#2563EB", "#2563EB", 10f)
            minHeight = dp(48f)
            setOnClickListener { show(forceSetupWizard = true) }
        }, LinearLayout.LayoutParams(0, dp(48f), 1f).apply { marginEnd = dp(8f) })
        actRow.addView(Button(activity).apply {
            isAllCaps = false
            text = "Disable"
            textSize = 13f
            setTextColor(Color.parseColor("#EF4444"))
            background = bg(if (dark) "#1A0B0D" else "#FEF2F2", "#EF4444", 10f)
            minHeight = dp(48f)
            setOnClickListener {
                AlertDialog.Builder(activity)
                    .setTitle("Disable App Lock?")
                    .setMessage("Clears your Master Lock and Duress PIN from app_lock/.")
                    .setPositiveButton("Disable") { _, _ ->
                        manager.disableMasterLock()
                        onPolicyChanged()
                        d.dismiss()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        }, LinearLayout.LayoutParams(0, dp(48f), 1f))
        statusCard.addView(actRow)
        body.addView(statusCard)

        // Security toggles card
        val togglesCard = makeCard(cardBg, strokeHex)
        togglesCard.addView(sectionHeader("Security Options", textPri))
        togglesCard.addView(makeSwitchRow("Device Fingerprint / Keyguard", "Use biometric prompt or screen lock fallback", cfg.biometricEnabled, textPri, textSec) { checked ->
            manager.updatePolicy { it.copy(biometricEnabled = checked) }
            onPolicyChanged()
        })
        togglesCard.addView(makeSwitchRow("Scrambled Keypad", "Randomize 0–9 digit positions on every lock", cfg.scrambleKeypad, textPri, textSec) { checked ->
            manager.updatePolicy { it.copy(scrambleKeypad = checked) }
            onPolicyChanged()
        })
        togglesCard.addView(makeSwitchRow("Invisible Pattern", "Hide connecting lines & glow trails while drawing", cfg.invisiblePattern, textPri, textSec) { checked ->
            manager.updatePolicy { it.copy(invisiblePattern = checked) }
            onPolicyChanged()
        })
        togglesCard.addView(makeSwitchRow("Lock on Screen Off", "Immediately re-lock FERRITE when display sleeps", cfg.lockOnScreenOff, textPri, textSec) { checked ->
            manager.updatePolicy { it.copy(lockOnScreenOff = checked) }
            onPolicyChanged()
        })
        togglesCard.addView(makeSwitchRow("Fake Crash Screen", "Show stock crash dialog (long-press Close or triple-tap top-right to bypass)", cfg.fakeCrashEnabled, textPri, textSec) { checked ->
            manager.updatePolicy { it.copy(fakeCrashEnabled = checked) }
            onPolicyChanged()
        })
        togglesCard.addView(makeSwitchRow("Targeted Anti-Tamper Guard", "Protects FERRITE App Info, Force Stop, Uninstall & Accessibility pages only (60s grace window)", cfg.antiTamperEnabled, textPri, textSec) { checked ->
            manager.updatePolicy { it.copy(antiTamperEnabled = checked) }
            onPolicyChanged()
        })
        body.addView(togglesCard)

        // FLAG_SECURE & Timeout selectors
        val policyCard = makeCard(cardBg, strokeHex)
        policyCard.addView(sectionHeader("Privacy & Auto-Lock", textPri))
        val secModes = AppLockManager.SecureWindowMode.values()
        val secBtn = Button(activity).apply {
            isAllCaps = false
            text = "Screenshot & Recents Shield: ${cfg.secureWindowMode.name.replace('_', ' ')}"
            textSize = 13f
            setTextColor(textPri)
            background = bg(if (dark) "#131620" else "#F1F5F9", strokeHex, 10f)
            minHeight = dp(48f)
            setOnClickListener {
                val cur = manager.getConfig().secureWindowMode
                val next = secModes[(secModes.indexOf(cur) + 1) % secModes.size]
                manager.updatePolicy { it.copy(secureWindowMode = next) }
                text = "Screenshot & Recents Shield: ${next.name.replace('_', ' ')}"
                onPolicyChanged()
            }
        }
        policyCard.addView(secBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48f)).apply {
            topMargin = dp(8f)
        })

        val timeouts = listOf(0L to "Immediate", 30_000L to "30 sec", 60_000L to "1 min", 300_000L to "5 min", 900_000L to "15 min")
        val timeoutBtn = Button(activity).apply {
            isAllCaps = false
            val curLabel = timeouts.firstOrNull { it.first == cfg.autoLockTimeoutMs }?.second ?: "Immediate"
            text = "Auto-Lock Timeout: $curLabel"
            textSize = 13f
            setTextColor(textPri)
            background = bg(if (dark) "#131620" else "#F1F5F9", strokeHex, 10f)
            minHeight = dp(48f)
            setOnClickListener {
                val curIdx = timeouts.indexOfFirst { it.first == manager.getConfig().autoLockTimeoutMs }.coerceAtLeast(0)
                val next = timeouts[(curIdx + 1) % timeouts.size]
                manager.updatePolicy { it.copy(autoLockTimeoutMs = next.first) }
                text = "Auto-Lock Timeout: ${next.second}"
                onPolicyChanged()
            }
        }
        policyCard.addView(timeoutBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48f)).apply {
            topMargin = dp(8f)
        })
        body.addView(policyCard)

        // Duress Decoy PIN card
        val duressCard = makeCard(cardBg, strokeHex)
        duressCard.addView(sectionHeader("Duress Decoy Code", textPri))
        duressCard.addView(TextView(activity).apply {
            text = if (manager.hasDuressSecret()) {
                "Configured · Entering this code opens a non-destructive empty decoy view with all 5 tabs visible."
            } else {
                "Optional · Must match your Master mode and differ from your Master code."
            }
            textSize = 12f
            setTextColor(textSec)
        }.apply { setPadding(0, dp(4f), 0, dp(8f)) })
        val duressRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        duressRow.addView(Button(activity).apply {
            isAllCaps = false
            text = if (manager.hasDuressSecret()) "Update Decoy" else "Set Decoy Code"
            textSize = 13f
            setTextColor(Color.parseColor("#F59E0B"))
            background = bg(if (dark) "#1F1607" else "#FFFBEB", "#F59E0B", 10f)
            minHeight = dp(48f)
            setOnClickListener { showDuressDialog(d) }
        }, LinearLayout.LayoutParams(0, dp(48f), 1f).apply { marginEnd = dp(8f) })
        if (manager.hasDuressSecret()) {
            duressRow.addView(Button(activity).apply {
                isAllCaps = false
                text = "Remove"
                textSize = 13f
                setTextColor(textSec)
                background = bg(if (dark) "#131620" else "#F1F5F9", strokeHex, 10f)
                minHeight = dp(48f)
                setOnClickListener {
                    manager.removeDuressSecret()
                    show()
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48f)))
        }
        duressCard.addView(duressRow)
        body.addView(duressCard)

        // Attempt Log card
        val logCard = makeCard(cardBg, strokeHex)
        val logHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val entries = manager.getAttemptLog()
        logHeader.addView(
            sectionHeader("Attempt Log (${entries.size}/50)", textPri),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        logHeader.addView(Button(activity).apply {
            isAllCaps = false
            text = "Clear"
            textSize = 12f
            setTextColor(textSec)
            background = null
            minHeight = dp(44f)
            setOnClickListener {
                manager.clearAttemptLog()
                show()
            }
        })
        logCard.addView(logHeader)
        if (entries.isEmpty()) {
            logCard.addView(TextView(activity).apply {
                text = "No authentication events recorded yet."
                textSize = 12f
                setTextColor(textSec)
            })
        } else {
            val fmt = SimpleDateFormat("MMM dd HH:mm:ss", Locale.US)
            entries.take(20).forEach { e ->
                val rowColor = when (e.outcome) {
                    AppLockManager.LockOutcome.FAILED, AppLockManager.LockOutcome.LOCKOUT -> "#EF4444"
                    AppLockManager.LockOutcome.UNLOCKED, AppLockManager.LockOutcome.BIOMETRIC_OK -> "#10B981"
                    else -> if (dark) "#9CA3AF" else "#64748B"
                }
                logCard.addView(TextView(activity).apply {
                    text = "${fmt.format(Date(e.timestampMs))}  ·  ${e.outcome.name}  (${e.methodLabel})"
                    textSize = 11f
                    typeface = android.graphics.Typeface.MONOSPACE
                    fontFeatureSettings = "tnum"
                    setTextColor(Color.parseColor(rowColor))
                    setPadding(0, dp(3f), 0, dp(3f))
                })
            }
        }
        body.addView(logCard)
    }

    private fun showDuressDialog(parentDialog: Dialog) {
        val mode = manager.getMasterMode()
        if (mode == AppLockManager.LockAuthMode.PATTERN) {
            val pv = PatternLockView(activity).apply {
                darkTheme = isDarkThemeProvider()
            }
            val dlg = AlertDialog.Builder(activity)
                .setTitle("Draw Duress Pattern")
                .setView(pv)
                .setNegativeButton("Cancel", null)
                .create()
            pv.onPatternComplete = { nodes ->
                val encoded = AppLockManager.encodePattern(nodes)
                manager.setDuressSecretAsync(encoded, mode) { ok ->
                    activity.runOnUiThread {
                        Toast.makeText(
                            activity,
                            if (ok) "Duress pattern saved" else "Must be 4+ dots and differ from Master",
                            Toast.LENGTH_SHORT
                        ).show()
                        if (ok) {
                            dlg.dismiss()
                            parentDialog.dismiss()
                            show()
                        } else {
                            pv.showError()
                        }
                    }
                }
            }
            dlg.show()
            return
        }

        val isPin = mode == AppLockManager.LockAuthMode.PIN
        val input = EditText(activity).apply {
            hint = if (isPin) "Decoy PIN (4–8 digits)" else "Decoy Password (min 4 chars)"
            inputType = if (isPin) {
                InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            setSingleLine(true)
        }
        AlertDialog.Builder(activity)
            .setTitle("Set Duress Decoy Code")
            .setMessage("Must differ from your Master code. Opening this code never modifies or deletes your real data.")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                manager.setDuressSecretAsync(input.text?.toString().orEmpty(), mode) { ok ->
                    activity.runOnUiThread {
                        Toast.makeText(
                            activity,
                            if (ok) "Duress decoy code saved" else "Invalid code or matches Master",
                            Toast.LENGTH_SHORT
                        ).show()
                        if (ok) show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun makeCard(fillHex: String, strokeHex: String): LinearLayout =
        LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = bg(fillHex, strokeHex, 14f)
            setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10f) }
        }

    private fun sectionHeader(textStr: String, colorInt: Int): TextView = TextView(activity).apply {
        text = textStr
        textSize = 13f
        setTypeface(null, Typeface.BOLD)
        setTextColor(colorInt)
    }

    private fun makeSwitchRow(
        title: String,
        subtitle: String,
        checked: Boolean,
        textPri: Int,
        textSec: Int,
        onToggle: (Boolean) -> Unit
    ): LinearLayout {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(52f)
            setPadding(0, dp(4f), 0, dp(4f))
        }
        val labels = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        labels.addView(TextView(activity).apply {
            text = title
            textSize = 13f
            setTextColor(textPri)
        })
        labels.addView(TextView(activity).apply {
            text = subtitle
            textSize = 11f
            setTextColor(textSec)
        })
        val sw = Switch(activity).apply {
            isChecked = checked
            minWidth = dp(48f)
            minHeight = dp(48f)
            setOnCheckedChangeListener { _, isChecked -> onToggle(isChecked) }
        }
        row.addView(labels, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(sw)
        return row
    }

    private fun discoverHomePackages(): Set<String> {
        return runCatching {
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val resolved = activity.packageManager.queryIntentActivities(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
            resolved.mapNotNull { it.activityInfo?.packageName }.toSet()
        }.getOrDefault(emptySet())
    }

    private fun discoverLaunchableApps(homePkgs: Set<String>): List<Pair<String, String>> {
        return runCatching {
            val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = activity.packageManager.queryIntentActivities(mainIntent, 0)
            val dedup = linkedMapOf<String, String>()
            resolved.forEach { info ->
                val pkg = info.activityInfo?.packageName ?: return@forEach
                if (AppLockManager.isCriticalSystemPackage(pkg, activity.packageName, homePkgs)) return@forEach
                val label = info.loadLabel(activity.packageManager)?.toString()?.trim().orEmpty().ifBlank { pkg }
                if (!dedup.containsKey(pkg)) dedup[pkg] = label
            }
            dedup.entries.map { it.key to it.value }.sortedBy { it.second.lowercase(Locale.US) }
        }.getOrDefault(emptyList())
    }

    private fun buildProtectedAppsTab(
        body: LinearLayout,
        dark: Boolean,
        cardBg: String,
        strokeHex: String,
        textPri: Int,
        textSec: Int
    ) {
        if (manager.duressSessionActive) {
            buildDecoyUnconfiguredView(body, dark, cardBg, strokeHex, textPri, textSec)
            return
        }

        val infoBanner = makeCard(cardBg, strokeHex)
        infoBanner.addView(TextView(activity).apply {
            text = "External Stealth Blocks (Fake Crash / Android security issue) expose zero unlock buttons on the overlay—unlock strictly here inside Protected Apps."
            textSize = 12f
            setTextColor(textSec)
        })
        body.addView(infoBanner)

        // Filter row: All | Protected | Stealth
        val filterRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("All", "Protected", "Stealth").forEachIndexed { idx, label ->
            val selected = appsFilterMode == idx
            filterRow.addView(Button(activity).apply {
                isAllCaps = false
                text = label
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setTextColor(if (selected) Color.WHITE else textPri)
                background = bg(if (selected) "#2563EB" else cardBg, if (selected) "#3B82F6" else strokeHex, 9f)
                minHeight = dp(44f)
                setOnClickListener {
                    appsFilterMode = idx
                    show()
                }
            }, LinearLayout.LayoutParams(0, dp(44f), 1f).apply {
                if (idx > 0) marginStart = dp(6f)
            })
        }
        body.addView(filterRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8f)
        })

        val listContainer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val homePkgs = discoverHomePackages()
        val apps = discoverLaunchableApps(homePkgs)

        fun renderApps() {
            listContainer.removeAllViews()
            val q = appsSearchQuery.trim().lowercase(Locale.US)
            val rulesMap = manager.getAllRules().associateBy { it.packageName }
            val filtered = apps.filter { (pkg, label) ->
                if (q.isNotBlank() && !label.lowercase(Locale.US).contains(q) && !pkg.lowercase(Locale.US).contains(q)) {
                    return@filter false
                }
                val rule = rulesMap[pkg]
                when (appsFilterMode) {
                    1 -> rule?.enabled == true
                    2 -> rule?.enabled == true && AppLockManager.isStealthMode(rule.protectionMode)
                    else -> true
                }
            }
            if (filtered.isEmpty()) {
                val empty = makeCard(cardBg, strokeHex)
                empty.addView(TextView(activity).apply {
                    text = "No matching apps found."
                    textSize = 13f
                    setTextColor(textSec)
                })
                listContainer.addView(empty)
                return
            }
            filtered.forEach { (pkg, label) ->
                val rule = rulesMap[pkg]
                val rowCard = makeCard(cardBg, strokeHex).apply {
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        if (pkg == "com.android.settings" && rule == null) {
                            AlertDialog.Builder(activity)
                                .setTitle("Protect Android Settings?")
                                .setMessage("Locking Settings can block troubleshooting if you forget your code. Prefer Anti-Tamper Guard on the FERRITE Lock tab unless you really want full Settings locking.")
                                .setPositiveButton("Configure") { _, _ -> openPerAppRuleEditor(pkg, label, null, homePkgs, dark, cardBg, strokeHex, textPri, textSec) }
                                .setNegativeButton("Cancel", null)
                                .show()
                        } else {
                            openPerAppRuleEditor(pkg, label, rule, homePkgs, dark, cardBg, strokeHex, textPri, textSec)
                        }
                    }
                }
                val topRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val labels = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                labels.addView(TextView(activity).apply {
                    text = label
                    textSize = 14f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(textPri)
                })
                val badgeText = when {
                    rule == null || !rule.enabled -> pkg
                    AppLockManager.isStealthMode(rule.protectionMode) && AppLockManager.isTemporaryStealthUnlockActive(rule, android.os.SystemClock.elapsedRealtime()) ->
                        if (rule.tempUnlockUntilScreenOff) "Temp Unlock (Until Screen Off)" else "Temp Unlock Active"
                    rule.protectionMode == AppLockManager.ProtectionMode.STEALTH_FAKE_CRASH -> "Stealth · Fake Crash"
                    rule.protectionMode == AppLockManager.ProtectionMode.STEALTH_CUSTOM_MESSAGE -> "Stealth · Custom Message"
                    rule.protectionMode == AppLockManager.ProtectionMode.BIOMETRIC_ONLY -> "Fingerprint / Keyguard"
                    rule.protectionMode == AppLockManager.ProtectionMode.CUSTOM_PIN -> "Custom PIN"
                    rule.protectionMode == AppLockManager.ProtectionMode.CUSTOM_PASSWORD -> "Custom Password"
                    rule.protectionMode == AppLockManager.ProtectionMode.CUSTOM_PATTERN -> "Custom Pattern"
                    else -> "Master Lock"
                }
                labels.addView(TextView(activity).apply {
                    text = badgeText
                    textSize = 11f
                    setTextColor(
                        if (rule?.enabled == true && AppLockManager.isStealthMode(rule.protectionMode)) {
                            Color.parseColor("#F59E0B")
                        } else if (rule?.enabled == true) {
                            Color.parseColor("#2563EB")
                        } else {
                            textSec
                        }
                    )
                })
                topRow.addView(labels, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                val sw = Switch(activity).apply {
                    isChecked = rule?.enabled == true
                    minWidth = dp(48f)
                    minHeight = dp(48f)
                    setOnCheckedChangeListener { _, checked ->
                        if (checked && pkg == "com.android.settings" && rule == null) {
                            isChecked = false
                            AlertDialog.Builder(activity)
                                .setTitle("Protect Android Settings?")
                                .setMessage("Use Targeted Anti-Tamper Guard unless you want all Settings screens locked.")
                                .setPositiveButton("Enable") { _, _ ->
                                    manager.upsertRule(AppLockManager.AppRule(pkg, label, enabled = true), homePkgs)
                                    renderApps()
                                }
                                .setNegativeButton("Cancel", null)
                                .show()
                            return@setOnCheckedChangeListener
                        }
                        val nextRule = (rule ?: AppLockManager.AppRule(pkg, label)).copy(enabled = checked)
                        manager.upsertRule(nextRule, homePkgs)
                        renderApps()
                    }
                }
                topRow.addView(sw)
                rowCard.addView(topRow)
                listContainer.addView(rowCard)
            }
        }

        val searchInput = EditText(activity).apply {
            hint = "Search installed apps..."
            setHintTextColor(textSec)
            setTextColor(textPri)
            setText(appsSearchQuery)
            setSingleLine(true)
            background = bg(cardBg, strokeHex, 10f)
            setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
            minHeight = dp(48f)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    appsSearchQuery = s?.toString().orEmpty()
                    renderApps()
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })
        }
        body.addView(searchInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(10f)
        })
        body.addView(listContainer)
        renderApps()
    }

    private fun openPerAppRuleEditor(
        pkg: String,
        label: String,
        existing: AppLockManager.AppRule?,
        homePkgs: Set<String>,
        dark: Boolean,
        cardBg: String,
        strokeHex: String,
        textPri: Int,
        textSec: Int
    ) {
        if (manager.duressSessionActive) return
        var working = existing ?: AppLockManager.AppRule(
            packageName = pkg,
            appLabel = label,
            enabled = true,
            protectionMode = AppLockManager.ProtectionMode.MASTER_LOCK
        )

        val editorDialog = Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = bg(if (dark) "#000000" else "#F8FAFC", strokeHex, 18f)
            setPadding(dp(16f), dp(14f), dp(16f), dp(14f))
        }
        root.addView(TextView(activity).apply {
            text = label
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            setTextColor(textPri)
        })
        root.addView(TextView(activity).apply {
            text = pkg
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(textSec)
        }.apply { setPadding(0, dp(2f), 0, dp(10f)) })

        val scroll = ScrollView(activity)
        val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        val modes = AppLockManager.ProtectionMode.values()
        val modeBtn = Button(activity).apply {
            isAllCaps = false
            text = "Mode: ${working.protectionMode.name.replace('_', ' ')}"
            textSize = 13f
            setTextColor(textPri)
            background = bg(cardBg, "#2563EB", 10f)
            minHeight = dp(48f)
        }
        val etTitle = EditText(activity).apply {
            hint = "Title (default: Android security issue)"
            setText(working.customTitle)
            setTextColor(textPri)
            setHintTextColor(textSec)
            minHeight = dp(48f)
        }
        val etMsg = EditText(activity).apply {
            hint = "Message"
            setText(working.customMessage)
            setTextColor(textPri)
            setHintTextColor(textSec)
            minHeight = dp(48f)
        }
        val etBtn = EditText(activity).apply {
            hint = "Button label (e.g. Close app / OK)"
            setText(working.customButtonLabel)
            setTextColor(textPri)
            setHintTextColor(textSec)
            minHeight = dp(48f)
        }
        val stealthCard = makeCard(cardBg, strokeHex)
        stealthCard.addView(sectionHeader("Stealth Dialog Text", textPri))
        stealthCard.addView(etTitle)
        stealthCard.addView(etMsg)
        stealthCard.addView(etBtn)

        val forceStopRow = makeSwitchRow(
            "ADB am force-stop on Stealth Close",
            "Off by default · Runs only when Local ADB / Daemon is connected",
            working.forceStopOnStealthClose,
            textPri,
            textSec
        ) { checked ->
            working = working.copy(forceStopOnStealthClose = checked)
        }
        stealthCard.addView(forceStopRow)

        val tempUnlockRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        tempUnlockRow.addView(Button(activity).apply {
            isAllCaps = false
            text = "Unlock 5m"
            textSize = 12f
            setTextColor(Color.parseColor("#10B981"))
            background = bg(if (dark) "#071A14" else "#ECFDF5", "#10B981", 10f)
            minHeight = dp(44f)
            setOnClickListener {
                manager.upsertRule(working, homePkgs)
                manager.grantTemporaryStealthUnlock(pkg, AppLockManager.TEMP_STEALTH_UNLOCK_5M_MS, untilScreenOff = false)
                Toast.makeText(activity, "Temporarily unlocked for 5 minutes", Toast.LENGTH_SHORT).show()
                editorDialog.dismiss()
                show()
            }
        }, LinearLayout.LayoutParams(0, dp(44f), 1f).apply { marginEnd = dp(6f) })
        tempUnlockRow.addView(Button(activity).apply {
            isAllCaps = false
            text = "Until Screen Off"
            textSize = 12f
            setTextColor(Color.parseColor("#F59E0B"))
            background = bg(if (dark) "#1F1607" else "#FFFBEB", "#F59E0B", 10f)
            minHeight = dp(44f)
            setOnClickListener {
                manager.upsertRule(working, homePkgs)
                manager.grantTemporaryStealthUnlock(pkg, null, untilScreenOff = true)
                Toast.makeText(activity, "Unlocked until screen turns off", Toast.LENGTH_SHORT).show()
                editorDialog.dismiss()
                show()
            }
        }, LinearLayout.LayoutParams(0, dp(44f), 1f))
        stealthCard.addView(tempUnlockRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(8f)
        })

        // Safe Preview Overlay (purely inside Lock Settings — NEVER triggers HOME, force-stop, or AudioGuard).
        stealthCard.addView(Button(activity).apply {
            isAllCaps = false
            text = "Preview Overlay"
            textSize = 13f
            setTextColor(Color.parseColor("#2563EB"))
            background = bg(if (dark) "#0B162C" else "#EFF6FF", "#2563EB", 10f)
            minHeight = dp(48f)
            setOnClickListener {
                val pvDialog = Dialog(activity).apply {
                    requestWindowFeature(Window.FEATURE_NO_TITLE)
                    window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                }
                val pvTitle = if (working.protectionMode == AppLockManager.ProtectionMode.STEALTH_FAKE_CRASH) {
                    AppLockManager.sanitizeStealthText(etTitle.text?.toString(), "Unfortunately, $label has stopped", 120)
                } else {
                    AppLockManager.sanitizeStealthText(etTitle.text?.toString(), AppLockManager.DEFAULT_STEALTH_TITLE, 120)
                }
                val pvMsg = AppLockManager.sanitizeStealthText(etMsg.text?.toString(), AppLockManager.DEFAULT_STEALTH_MESSAGE, 260)
                val pvBtn = AppLockManager.sanitizeStealthText(etBtn.text?.toString(), "Close app", 32)
                pvDialog.setContentView(
                    LockPromptViews.buildFakeCrashGateView(
                        context = activity,
                        title = pvTitle,
                        message = pvMsg,
                        buttonLabel = pvBtn,
                        dark = dark,
                        allowOwnerBypass = false,
                        onCloseClicked = { pvDialog.dismiss() },
                        onOwnerBypass = null
                    )
                )
                val dm = activity.resources.displayMetrics
                pvDialog.window?.setLayout(dm.widthPixels, (dm.heightPixels * 0.72f).toInt())
                pvDialog.show()
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48f)).apply { topMargin = dp(8f) })

        val customSecretCard = makeCard(cardBg, strokeHex)
        customSecretCard.addView(sectionHeader("Custom App Secret", textPri))
        customSecretCard.addView(Button(activity).apply {
            isAllCaps = false
            text = if (manager.hasAppCustomSecret(pkg)) "Update App Secret" else "Set App Secret"
            textSize = 13f
            setTextColor(Color.WHITE)
            background = bg("#2563EB", "#2563EB", 10f)
            minHeight = dp(48f)
            setOnClickListener {
                val authMode = AppLockManager.getDefaultLockAuthModeForRule(working)
                showCustomAppSecretDialog(pkg, label, authMode)
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48f)).apply { topMargin = dp(6f) })

        val relockOptions = listOf(0L to "Immediate", 30_000L to "30 sec", 60_000L to "1 min", 300_000L to "5 min")
        val relockBtn = Button(activity).apply {
            isAllCaps = false
            val cur = relockOptions.firstOrNull { it.first == working.relockTimeoutMs }?.second ?: "Immediate"
            text = "Re-lock Policy: $cur"
            textSize = 13f
            setTextColor(textPri)
            background = bg(cardBg, strokeHex, 10f)
            minHeight = dp(48f)
            setOnClickListener {
                val idx = relockOptions.indexOfFirst { it.first == working.relockTimeoutMs }.coerceAtLeast(0)
                val next = relockOptions[(idx + 1) % relockOptions.size]
                working = working.copy(relockTimeoutMs = next.first)
                text = "Re-lock Policy: ${next.second}"
            }
        }

        fun refreshEditorSections() {
            val isStealth = AppLockManager.isStealthMode(working.protectionMode)
            val isCustom = working.protectionMode == AppLockManager.ProtectionMode.CUSTOM_PIN ||
                working.protectionMode == AppLockManager.ProtectionMode.CUSTOM_PASSWORD ||
                working.protectionMode == AppLockManager.ProtectionMode.CUSTOM_PATTERN
            stealthCard.visibility = if (isStealth) View.VISIBLE else View.GONE
            customSecretCard.visibility = if (isCustom) View.VISIBLE else View.GONE
            relockBtn.visibility = if (isStealth) View.GONE else View.VISIBLE
            modeBtn.text = "Mode: ${working.protectionMode.name.replace('_', ' ')}"
        }

        modeBtn.setOnClickListener {
            val idx = modes.indexOf(working.protectionMode).coerceAtLeast(0)
            val next = modes[(idx + 1) % modes.size]
            working = working.copy(
                protectionMode = next,
                customTitle = when (next) {
                    AppLockManager.ProtectionMode.STEALTH_FAKE_CRASH -> "Unfortunately, $label has stopped"
                    AppLockManager.ProtectionMode.STEALTH_CUSTOM_MESSAGE -> AppLockManager.DEFAULT_STEALTH_TITLE
                    else -> working.customTitle
                }
            )
            etTitle.setText(working.customTitle)
            refreshEditorSections()
        }

        content.addView(modeBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48f)).apply { bottomMargin = dp(8f) })
        content.addView(relockBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48f)).apply { bottomMargin = dp(8f) })
        content.addView(customSecretCard)
        content.addView(stealthCard)
        refreshEditorSections()

        val footer = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        if (existing != null) {
            footer.addView(Button(activity).apply {
                isAllCaps = false
                text = "Remove"
                textSize = 13f
                setTextColor(Color.parseColor("#EF4444"))
                background = bg(if (dark) "#1A0B0D" else "#FEF2F2", "#EF4444", 10f)
                minHeight = dp(48f)
                setOnClickListener {
                    manager.removeRule(pkg)
                    editorDialog.dismiss()
                    show()
                }
            }, LinearLayout.LayoutParams(0, dp(48f), 1f).apply { marginEnd = dp(8f) })
        }
        footer.addView(Button(activity).apply {
            isAllCaps = false
            text = "Save Rule"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = bg("#2563EB", "#2563EB", 10f)
            minHeight = dp(48f)
            setOnClickListener {
                working = working.copy(
                    enabled = true,
                    customTitle = etTitle.text?.toString().orEmpty(),
                    customMessage = etMsg.text?.toString().orEmpty(),
                    customButtonLabel = etBtn.text?.toString().orEmpty()
                )
                manager.upsertRule(working, homePkgs)
                editorDialog.dismiss()
                show()
            }
        }, LinearLayout.LayoutParams(0, dp(48f), 1f))
        root.addView(footer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10f)
        })

        editorDialog.setContentView(root)
        val dm = activity.resources.displayMetrics
        editorDialog.window?.setLayout((dm.widthPixels * 0.94f).toInt(), (dm.heightPixels * 0.82f).toInt())
        editorDialog.show()
    }

    private fun showCustomAppSecretDialog(pkg: String, label: String, mode: AppLockManager.LockAuthMode) {
        if (mode == AppLockManager.LockAuthMode.PATTERN) {
            val pv = PatternLockView(activity).apply { darkTheme = isDarkThemeProvider() }
            val dlg = AlertDialog.Builder(activity)
                .setTitle("Pattern for $label")
                .setView(pv)
                .setNegativeButton("Cancel", null)
                .create()
            pv.onPatternComplete = { nodes ->
                val encoded = AppLockManager.encodePattern(nodes)
                manager.setAppCustomSecretAsync(pkg, encoded, mode) { ok ->
                    activity.runOnUiThread {
                        Toast.makeText(activity, if (ok) "Saved custom pattern" else "Connect 4+ dots", Toast.LENGTH_SHORT).show()
                        if (ok) dlg.dismiss() else pv.showError()
                    }
                }
            }
            dlg.show()
            return
        }
        val isPin = mode == AppLockManager.LockAuthMode.PIN
        val input = EditText(activity).apply {
            hint = if (isPin) "Custom PIN (4–8 digits)" else "Custom Password (min 4 chars)"
            inputType = if (isPin) {
                InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            setSingleLine(true)
        }
        AlertDialog.Builder(activity)
            .setTitle("Secret for $label")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                manager.setAppCustomSecretAsync(pkg, input.text?.toString().orEmpty(), mode) { ok ->
                    activity.runOnUiThread {
                        Toast.makeText(activity, if (ok) "Custom secret saved" else "Invalid code", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
