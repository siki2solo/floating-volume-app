package com.example.floatingvolume

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.text.method.HideReturnsTransformationMethod
import android.text.method.PasswordTransformationMethod
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Reusable AMOLED / Light lock prompt views (PIN w/ scramble, Password, Pattern, Lockout countdown,
 * and neutral stock-styled Fake Crash view).
 */
object LockPromptViews {

    class LockGateHandle(
        val root: View,
        private val onErrorImpl: (String) -> Unit,
        private val onLockoutImpl: (Long) -> Unit,
        private val onResetInputImpl: () -> Unit,
        private val onDisposeImpl: () -> Unit
    ) {
        fun showError(message: String) = onErrorImpl(message)
        fun showLockout(remainingMs: Long) = onLockoutImpl(remainingMs)
        fun resetInput() = onResetInputImpl()
        fun dispose() = onDisposeImpl()
    }

    private fun dp(context: Context, value: Float): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()

    private fun roundedBg(fillHex: String, strokeHex: String?, radiusDp: Float, context: Context): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * context.resources.displayMetrics.density
            setColor(Color.parseColor(fillHex))
            if (strokeHex != null) {
                setStroke(dp(context, 1f), Color.parseColor(strokeHex))
            }
        }

    fun buildLockGateView(
        context: Context,
        title: String,
        subtitle: String,
        mode: AppLockManager.LockAuthMode,
        dark: Boolean,
        scrambleKeypad: Boolean,
        invisiblePattern: Boolean,
        showBiometricButton: Boolean,
        showCancelButton: Boolean,
        initialLockoutMs: Long,
        onSubmit: (String) -> Unit,
        onRequestBiometric: (() -> Unit)? = null,
        onCancel: (() -> Unit)? = null,
        failedAttemptsCount: Int = 0,
        onRequestDeviceCredential: (() -> Unit)? = null
    ): LockGateHandle {
        val handler = Handler(Looper.getMainLooper())
        var lockoutUntilElapsed = if (initialLockoutMs > 0L) SystemClock.elapsedRealtime() + initialLockoutMs else 0L
        var currentPin = ""

        val bgHex = if (dark) "#000000" else "#F8FAFC"
        val cardHex = if (dark) "#0E0E12" else "#FFFFFF"
        val strokeHex = if (dark) "#1E1E26" else "#E2E8F0"
        val textPrimary = Color.parseColor(if (dark) "#F2F2F5" else "#0F172A")
        val textSecondary = Color.parseColor(if (dark) "#9CA3AF" else "#64748B")
        val accentBlue = "#2563EB"
        val errorRed = Color.parseColor("#EF4444")

        val root = FrameLayout(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.parseColor(bgHex))
            isClickable = true
            isFocusable = true
        }

        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(context, 24f), dp(context, 36f), dp(context, 24f), dp(context, 24f))
        }
        val colParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        )
        root.addView(column, colParams)

        val badge = FrameLayout(context).apply {
            background = roundedBg(if (dark) "#0B162C" else "#EFF6FF", "#2563EB", 16f, context)
        }
        val lockIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_app_lock)
            setColorFilter(Color.parseColor(accentBlue))
        }
        badge.addView(
            lockIcon,
            FrameLayout.LayoutParams(dp(context, 28f), dp(context, 28f), Gravity.CENTER)
        )
        column.addView(badge, LinearLayout.LayoutParams(dp(context, 58f), dp(context, 58f)))

        val tvTitle = TextView(context).apply {
            text = title
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(textPrimary)
            gravity = Gravity.CENTER
        }
        column.addView(
            tvTitle,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(context, 14f) }
        )

        val tvSubtitle = TextView(context).apply {
            text = subtitle
            textSize = 13f
            setTextColor(textSecondary)
            gravity = Gravity.CENTER
        }
        column.addView(
            tvSubtitle,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(context, 4f) }
        )

        val tvAttemptCount = TextView(context).apply {
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setTextColor(Color.parseColor("#F59E0B"))
            gravity = Gravity.CENTER
            visibility = if (failedAttemptsCount > 0) View.VISIBLE else View.GONE
            text = if (failedAttemptsCount > 0) "Failed attempts: $failedAttemptsCount" else ""
        }
        column.addView(
            tvAttemptCount,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(context, 4f) }
        )

        val tvError = TextView(context).apply {
            textSize = 13f
            setTextColor(errorRed)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            gravity = Gravity.CENTER
            minHeight = dp(context, 24f)
            visibility = View.INVISIBLE
        }
        column.addView(
            tvError,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(context, 6f) }
        )

        var pinDotsContainer: LinearLayout? = null
        var patternViewRef: PatternLockView? = null
        var passwordInputRef: EditText? = null
        val inputViews = ArrayList<View>()

        val updatePinDots: () -> Unit = {
            pinDotsContainer?.let { container ->
                val count = currentPin.length.coerceAtLeast(0)
                val totalDots = if (count > 6) AppLockManager.MAX_PIN_LEN else 6
                container.removeAllViews()
                for (i in 0 until totalDots) {
                    val dot = View(context).apply {
                        val filled = i < count
                        background = roundedBg(
                            fillHex = if (filled) accentBlue else if (dark) "#1E1E26" else "#CBD5E1",
                            strokeHex = null,
                            radiusDp = 7f,
                            context = context
                        )
                    }
                    container.addView(
                        dot,
                        LinearLayout.LayoutParams(dp(context, 12f), dp(context, 12f)).apply {
                            marginStart = dp(context, 6f)
                            marginEnd = dp(context, 6f)
                        }
                    )
                }
            }
        }

        val setInputsEnabled: (Boolean) -> Unit = { enabled ->
            inputViews.forEach { it.isEnabled = enabled }
            patternViewRef?.inputEnabled = enabled
            passwordInputRef?.isEnabled = enabled
        }

        val tickRunnable = object : Runnable {
            override fun run() {
                val rem = (lockoutUntilElapsed - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                if (rem > 0L) {
                    setInputsEnabled(false)
                    tvError.visibility = View.VISIBLE
                    tvError.text = "Locked · ${AppLockManager.formatCountdownMmSs(rem)}"
                    handler.postDelayed(this, 500L)
                } else {
                    lockoutUntilElapsed = 0L
                    setInputsEnabled(true)
                    if (tvError.text.toString().startsWith("Locked")) {
                        tvError.visibility = View.INVISIBLE
                        tvError.text = ""
                    }
                }
            }
        }

        when (mode) {
            AppLockManager.LockAuthMode.PIN -> {
                val dotsRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                    setPadding(0, dp(context, 6f), 0, dp(context, 14f))
                }
                pinDotsContainer = dotsRow
                column.addView(dotsRow)
                updatePinDots()

                val digits = if (scrambleKeypad) {
                    AppLockManager.buildScrambledKeypadDigits()
                } else {
                    listOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 0)
                }
                val keysGrid = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                }
                val rows = listOf(
                    listOf(digits[0], digits[1], digits[2]),
                    listOf(digits[3], digits[4], digits[5]),
                    listOf(digits[6], digits[7], digits[8]),
                    listOf(-1, digits[9], -2) // -1 backspace, -2 unlock/ok
                )
                for (rowVals in rows) {
                    val row = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER
                    }
                    for (code in rowVals) {
                        val keyBtn = Button(context).apply {
                            isAllCaps = false
                            text = when (code) {
                                -1 -> "⌫"
                                -2 -> "OK"
                                else -> code.toString()
                            }
                            textSize = if (code >= 0) 20f else 14f
                            typeface = Typeface.MONOSPACE
                            fontFeatureSettings = "tnum"
                            setTextColor(if (code == -2) Color.WHITE else textPrimary)
                            background = roundedBg(
                                fillHex = if (code == -2) accentBlue else cardHex,
                                strokeHex = if (code == -2) accentBlue else strokeHex,
                                radiusDp = 16f,
                                context = context
                            )
                            minWidth = 0
                            minHeight = dp(context, 56f)
                            setOnClickListener {
                                it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                when (code) {
                                    -1 -> {
                                        if (currentPin.isNotEmpty()) {
                                            currentPin = currentPin.dropLast(1)
                                            updatePinDots()
                                        }
                                    }
                                    -2 -> {
                                        if (currentPin.length >= AppLockManager.MIN_PIN_LEN) {
                                            onSubmit(currentPin)
                                        } else {
                                            tvError.visibility = View.VISIBLE
                                            tvError.text = "Enter ${AppLockManager.MIN_PIN_LEN}–${AppLockManager.MAX_PIN_LEN} digits"
                                        }
                                    }
                                    else -> {
                                        if (currentPin.length < AppLockManager.MAX_PIN_LEN) {
                                            currentPin += code.toString()
                                            updatePinDots()
                                        }
                                    }
                                }
                            }
                        }
                        inputViews.add(keyBtn)
                        row.addView(
                            keyBtn,
                            LinearLayout.LayoutParams(dp(context, 78f), dp(context, 56f)).apply {
                                setMargins(dp(context, 6f), dp(context, 5f), dp(context, 6f), dp(context, 5f))
                            }
                        )
                    }
                    keysGrid.addView(row)
                }
                column.addView(keysGrid)
            }
            AppLockManager.LockAuthMode.PASSWORD -> {
                val inputRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = roundedBg(cardHex, strokeHex, 14f, context)
                    setPadding(dp(context, 12f), dp(context, 4f), dp(context, 6f), dp(context, 4f))
                }
                var revealed = false
                val edit = EditText(context).apply {
                    hint = "Enter password"
                    setHintTextColor(textSecondary)
                    setTextColor(textPrimary)
                    background = null
                    textSize = 15f
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                    transformationMethod = PasswordTransformationMethod.getInstance()
                    setSingleLine(true)
                    minHeight = dp(context, 48f)
                }
                passwordInputRef = edit
                val toggleEye = Button(context).apply {
                    isAllCaps = false
                    text = "Show"
                    textSize = 12f
                    setTextColor(Color.parseColor(accentBlue))
                    background = null
                    minWidth = dp(context, 48f)
                    minHeight = dp(context, 48f)
                    setOnClickListener {
                        revealed = !revealed
                        edit.transformationMethod = if (revealed) {
                            HideReturnsTransformationMethod.getInstance()
                        } else {
                            PasswordTransformationMethod.getInstance()
                        }
                        edit.setSelection(edit.text?.length ?: 0)
                        text = if (revealed) "Hide" else "Show"
                    }
                }
                inputViews.add(toggleEye)
                inputRow.addView(edit, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                inputRow.addView(toggleEye, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 48f)))
                column.addView(
                    inputRow,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(context, 8f) }
                )

                val btnUnlock = Button(context).apply {
                    isAllCaps = false
                    text = "Unlock"
                    textSize = 14f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.WHITE)
                    background = roundedBg(accentBlue, accentBlue, 12f, context)
                    minHeight = dp(context, 48f)
                    setOnClickListener {
                        onSubmit(edit.text?.toString().orEmpty())
                    }
                }
                inputViews.add(btnUnlock)
                column.addView(
                    btnUnlock,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(context, 48f)
                    ).apply { topMargin = dp(context, 12f) }
                )
            }
            AppLockManager.LockAuthMode.PATTERN -> {
                val patternView = PatternLockView(context).apply {
                    this.darkTheme = dark
                    this.invisiblePattern = invisiblePattern
                    onPatternComplete = { nodes ->
                        if (nodes.size < AppLockManager.MIN_PATTERN_NODES) {
                            tvError.visibility = View.VISIBLE
                            tvError.text = "Connect at least ${AppLockManager.MIN_PATTERN_NODES} dots"
                            showError()
                        } else {
                            onSubmit(AppLockManager.encodePattern(nodes))
                        }
                    }
                }
                patternViewRef = patternView
                column.addView(
                    patternView,
                    LinearLayout.LayoutParams(dp(context, 260f), dp(context, 260f)).apply {
                        topMargin = dp(context, 6f)
                    }
                )
            }
        }

        val footerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        if (showBiometricButton && onRequestBiometric != null) {
            val bioBtn = Button(context).apply {
                isAllCaps = false
                text = "Fingerprint"
                textSize = 12.5f
                setTextColor(Color.parseColor("#10B981"))
                background = roundedBg(if (dark) "#071A14" else "#ECFDF5", "#10B981", 12f, context)
                minHeight = dp(context, 48f)
                setPadding(dp(context, 12f), 0, dp(context, 12f), 0)
                setOnClickListener { onRequestBiometric() }
            }
            footerRow.addView(
                bioBtn,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 48f)).apply {
                    marginEnd = dp(context, 8f)
                }
            )
        }
        if (onRequestDeviceCredential != null) {
            val credBtn = Button(context).apply {
                isAllCaps = false
                text = "Device Lock"
                textSize = 12.5f
                setTextColor(Color.parseColor(accentBlue))
                background = roundedBg(if (dark) "#0B162C" else "#EFF6FF", accentBlue, 12f, context)
                minHeight = dp(context, 48f)
                setPadding(dp(context, 12f), 0, dp(context, 12f), 0)
                setOnClickListener { onRequestDeviceCredential() }
            }
            footerRow.addView(
                credBtn,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 48f)).apply {
                    marginEnd = if (showCancelButton) dp(context, 8f) else 0
                }
            )
        }
        if (showCancelButton && onCancel != null) {
            val cancelBtn = Button(context).apply {
                isAllCaps = false
                text = "Cancel"
                textSize = 12.5f
                setTextColor(textSecondary)
                background = roundedBg(cardHex, strokeHex, 12f, context)
                minHeight = dp(context, 48f)
                setPadding(dp(context, 14f), 0, dp(context, 14f), 0)
                setOnClickListener { onCancel() }
            }
            footerRow.addView(
                cancelBtn,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 48f))
            )
        }
        if (footerRow.childCount > 0) {
            column.addView(
                footerRow,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(context, 16f) }
            )
        }

        if (initialLockoutMs > 0L) {
            handler.post(tickRunnable)
        }

        return LockGateHandle(
            root = root,
            onErrorImpl = { msg ->
                handler.post {
                    tvError.visibility = View.VISIBLE
                    tvError.text = msg
                    currentPin = ""
                    updatePinDots()
                    passwordInputRef?.setText("")
                    patternViewRef?.showError()
                    column.animate().translationX(dp(context, 8f).toFloat()).setDuration(45L).withEndAction {
                        column.animate().translationX(-dp(context, 8f).toFloat()).setDuration(55L).withEndAction {
                            column.animate().translationX(0f).setDuration(45L).start()
                        }.start()
                    }.start()
                }
            },
            onLockoutImpl = { remMs ->
                handler.post {
                    lockoutUntilElapsed = SystemClock.elapsedRealtime() + remMs
                    currentPin = ""
                    updatePinDots()
                    passwordInputRef?.setText("")
                    patternViewRef?.clearPattern()
                    handler.removeCallbacks(tickRunnable)
                    handler.post(tickRunnable)
                }
            },
            onResetInputImpl = {
                handler.post {
                    currentPin = ""
                    updatePinDots()
                    passwordInputRef?.setText("")
                    patternViewRef?.clearPattern()
                    tvError.visibility = View.INVISIBLE
                }
            },
            onDisposeImpl = {
                handler.removeCallbacksAndMessages(null)
            }
        )
    }

    /**
     * Neutral stock-Android style Fake Crash / Security Issue screen.
     * For FERRITE self-lock, allowOwnerBypass = true enables long-press Close app OR triple-tap corner.
     * For external device apps in Wave 2, allowOwnerBypass = false strictly exposes zero bypasses.
     */
    fun buildFakeCrashGateView(
        context: Context,
        title: String,
        message: String,
        buttonLabel: String,
        dark: Boolean,
        allowOwnerBypass: Boolean,
        onCloseClicked: () -> Unit,
        onOwnerBypass: (() -> Unit)? = null
    ): View {
        val backdrop = FrameLayout(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.parseColor(if (dark) "#0B0B0D" else "#E5E7EB"))
            isClickable = true
            isFocusable = true
        }

        val cardBg = if (dark) "#1F1F24" else "#FFFFFF"
        val textPri = Color.parseColor(if (dark) "#F3F4F6" else "#111827")
        val textSec = Color.parseColor(if (dark) "#9CA3AF" else "#4B5563")

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(cardBg, if (dark) "#2E2E36" else "#D1D5DB", 20f, context)
            setPadding(dp(context, 22f), dp(context, 22f), dp(context, 22f), dp(context, 14f))
        }
        val tvTitle = TextView(context).apply {
            text = title
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(textPri)
        }
        val tvMsg = TextView(context).apply {
            text = message
            textSize = 14f
            setTextColor(textSec)
        }
        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        val btnClose = Button(context).apply {
            isAllCaps = false
            text = buttonLabel
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(if (dark) "#93C5FD" else "#1D4ED8"))
            background = null
            minHeight = dp(context, 48f)
            setPadding(dp(context, 16f), 0, dp(context, 16f), 0)
            setOnClickListener { onCloseClicked() }
            if (allowOwnerBypass && onOwnerBypass != null) {
                setOnLongClickListener {
                    it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    onOwnerBypass()
                    true
                }
            }
        }
        btnRow.addView(btnClose)
        card.addView(tvTitle)
        card.addView(
            tvMsg,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(context, 10f) }
        )
        card.addView(
            btnRow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(context, 14f) }
        )

        backdrop.addView(
            card,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            ).apply {
                marginStart = dp(context, 28f)
                marginEnd = dp(context, 28f)
            }
        )

        if (allowOwnerBypass && onOwnerBypass != null) {
            var tapCount = 0
            var firstTapAt = 0L
            val cornerBypass = View(context).apply {
                setOnClickListener {
                    val now = SystemClock.elapsedRealtime()
                    if (firstTapAt == 0L || now - firstTapAt > 1_200L) {
                        firstTapAt = now
                        tapCount = 1
                    } else {
                        tapCount += 1
                    }
                    if (tapCount >= 3) {
                        tapCount = 0
                        firstTapAt = 0L
                        onOwnerBypass()
                    }
                }
            }
            backdrop.addView(
                cornerBypass,
                FrameLayout.LayoutParams(dp(context, 64f), dp(context, 64f), Gravity.TOP or Gravity.END)
            )
        }

        return backdrop
    }
}
