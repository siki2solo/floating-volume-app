package com.example.floatingvolume

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.example.floatingvolume.gamehub.CrosshairOverlayController

/**
 * Lightweight transparent trampoline Activity for external app BiometricPrompt / Keyguard auth.
 *
 * Manifest flags: exported=false, excludeFromRecents=true,
 * launchMode=singleTop, taskAffinity=${applicationId}.lock_auth (noHistory intentionally omitted so slow PIN/biometric UI survives).
 *
 * Gives its root view an opaque FLAG_SECURE backing while authenticating so zero frames of the
 * blocked app flash behind it, yields DeviceAppLockOverlay WITHOUT releasing AudioGuard, and
 * restores DeviceAppLockOverlay immediately on cancel/error/failure or Master fallback.
 */
class LockAuthActivity : Activity() {

    private val uiHandler = Handler(Looper.getMainLooper())
    private var cancelSignal: CancellationSignal? = null
    private var targetPkg: String = ""
    private var appLabel: String = "App"
    private var isAntiTamper: Boolean = false
    private var authCompletedSuccess: Boolean = false
    private var authLaunched: Boolean = false
    private var waitingForSystemCredential: Boolean = false
    private var credentialIntentDispatched: Boolean = false
    private var credentialResultReceived: Boolean = false
    private var credentialWatchdog: Runnable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val lp = window.attributes
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            window.attributes = lp
        }

        targetPkg = intent?.getStringExtra(EXTRA_TARGET_PKG).orEmpty()
        appLabel = intent?.getStringExtra(EXTRA_APP_LABEL).orEmpty().ifBlank { "Protected App" }
        isAntiTamper = intent?.getBooleanExtra(EXTRA_IS_ANTI_TAMPER, false) == true

        val prefs = FloatingVolumeService.openCanonicalPrefs(this)
        val dark = prefs.getBoolean(FloatingVolumeService.KEY_DARK_THEME, true)
        setContentView(buildOpaqueBackingView(dark))

        // Yield overlay so BiometricPrompt / Keyguard stays visible & touchable (AudioGuard stays active).
        DeviceAppLockOverlay.notifyAuthActivityActive(true)
    }

    override fun onResume() {
        super.onResume()
        DeviceAppLockOverlay.notifyAuthActivityActive(true)
        runCatching { CrosshairOverlayController.hideTouchLock() }
        if (credentialIntentDispatched && !credentialResultReceived && !authCompletedSuccess) {
            // System credential UI closed/dropped without firing onActivityResult — recover cleanly
            waitingForSystemCredential = false
            credentialIntentDispatched = false
            clearCredentialWatchdog()
            finishWithFailure(requestMasterFallback = false)
            return
        }
        if (!authLaunched) {
            authLaunched = true
            uiHandler.post { launchBiometricOrKeyguard() }
        }
    }

    private fun buildOpaqueBackingView(dark: Boolean): FrameLayout {
        val density = resources.displayMetrics.density
        fun dp(v: Float): Int = (v * density + 0.5f).toInt()
        val root = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.parseColor(if (dark) "#000000" else "#F8FAFC"))
            filterTouchesWhenObscured = true
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24f), dp(24f), dp(24f), dp(24f))
        }
        col.addView(TextView(this).apply {
            text = if (isAntiTamper) "Verify FERRITE Owner" else "Unlock $appLabel"
            textSize = 19f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(if (dark) "#F2F2F5" else "#0F172A"))
            gravity = Gravity.CENTER
        })
        col.addView(TextView(this).apply {
            text = "Confirm your fingerprint or device screen lock."
            textSize = 13f
            setTextColor(Color.parseColor(if (dark) "#9CA3AF" else "#64748B"))
            gravity = Gravity.CENTER
            setPadding(0, dp(6f), 0, dp(22f))
        })
        val fallbackBtn = Button(this).apply {
            isAllCaps = false
            text = "Use Master Lock"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 12f * density
                setColor(Color.parseColor("#2563EB"))
            }
            minHeight = dp(48f)
            setPadding(dp(20f), 0, dp(20f), 0)
            filterTouchesWhenObscured = true
            setOnClickListener { finishWithFailure(requestMasterFallback = true) }
        }
        col.addView(fallbackBtn)
        col.addView(Button(this).apply {
            isAllCaps = false
            text = "Cancel"
            textSize = 13f
            setTextColor(Color.parseColor(if (dark) "#9CA3AF" else "#64748B"))
            background = null
            minHeight = dp(48f)
            setOnClickListener { finishWithFailure(requestMasterFallback = false) }
        })
        root.addView(
            col,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )
        return root
    }

    private fun launchBiometricOrKeyguard() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching {
                val cancel = CancellationSignal()
                cancelSignal?.cancel()
                cancelSignal = cancel
                val builder = BiometricPrompt.Builder(this)
                    .setTitle(if (isAntiTamper) "FERRITE Protection" else "Unlock $appLabel")
                    .setSubtitle("Verify identity to open")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    builder.setAllowedAuthenticators(
                        BiometricManager.Authenticators.BIOMETRIC_WEAK or
                            BiometricManager.Authenticators.DEVICE_CREDENTIAL
                    )
                } else if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
                    @Suppress("DEPRECATION")
                    builder.setDeviceCredentialAllowed(true)
                } else {
                    builder.setNegativeButton("Use Master Lock", mainExecutor) { _, _ ->
                        finishWithFailure(requestMasterFallback = true)
                    }
                }
                builder.build().authenticate(
                    cancel,
                    mainExecutor,
                    object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                            uiHandler.post { finishWithSuccess() }
                        }

                        override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                            uiHandler.post {
                                if (errorCode == BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED ||
                                    errorCode == BiometricPrompt.BIOMETRIC_ERROR_CANCELED
                                ) {
                                    finishWithFailure(requestMasterFallback = false)
                                } else {
                                    launchKeyguardFallback()
                                }
                            }
                        }

                        override fun onAuthenticationFailed() = Unit
                    }
                )
            }.onFailure { launchKeyguardFallback() }
        } else {
            launchKeyguardFallback()
        }
    }

    private fun launchKeyguardFallback() {
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (km == null || !km.isKeyguardSecure) {
            finishWithFailure(requestMasterFallback = true)
            return
        }
        @Suppress("DEPRECATION")
        val confirmIntent = km.createConfirmDeviceCredentialIntent(
            if (isAntiTamper) "FERRITE Protection" else "Unlock $appLabel",
            "Confirm your device screen lock"
        )
        if (confirmIntent != null) {
            waitingForSystemCredential = true
            credentialIntentDispatched = true
            credentialResultReceived = false
            scheduleCredentialWatchdog()
            @Suppress("DEPRECATION")
            runCatching { startActivityForResult(confirmIntent, REQ_DEVICE_CREDENTIAL) }
                .onFailure {
                    clearCredentialWatchdog()
                    waitingForSystemCredential = false
                    credentialIntentDispatched = false
                    finishWithFailure(requestMasterFallback = true)
                }
        } else {
            finishWithFailure(requestMasterFallback = true)
        }
    }

    private fun scheduleCredentialWatchdog() {
        clearCredentialWatchdog()
        val r = Runnable {
            if (!authCompletedSuccess && !credentialResultReceived && waitingForSystemCredential) {
                waitingForSystemCredential = false
                credentialIntentDispatched = false
                finishWithFailure(requestMasterFallback = false)
            }
        }
        credentialWatchdog = r
        uiHandler.postDelayed(r, CREDENTIAL_WAIT_TIMEOUT_MS)
    }

    private fun clearCredentialWatchdog() {
        credentialWatchdog?.let { uiHandler.removeCallbacks(it) }
        credentialWatchdog = null
    }

    @Deprecated("Required for API 26-28 Keyguard fallback trampoline")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_DEVICE_CREDENTIAL) {
            credentialResultReceived = true
            credentialIntentDispatched = false
            waitingForSystemCredential = false
            clearCredentialWatchdog()
            if (resultCode == RESULT_OK) {
                finishWithSuccess()
            } else {
                finishWithFailure(requestMasterFallback = false)
            }
        }
    }

    private fun finishWithSuccess() {
        if (authCompletedSuccess) return
        authCompletedSuccess = true
        waitingForSystemCredential = false
        credentialIntentDispatched = false
        clearCredentialWatchdog()
        DeviceAppLockOverlay.clearAuthYieldLease()
        DeviceAppLockOverlay.onExternalAuthResult(targetPkg, isAntiTamper, success = true, requestMasterFallback = false)
        finish()
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    private fun finishWithFailure(requestMasterFallback: Boolean) {
        if (authCompletedSuccess) return
        waitingForSystemCredential = false
        credentialIntentDispatched = false
        clearCredentialWatchdog()
        DeviceAppLockOverlay.clearAuthYieldLease()
        DeviceAppLockOverlay.onExternalAuthResult(targetPkg, isAntiTamper, success = false, requestMasterFallback = requestMasterFallback)
        finish()
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    override fun onDestroy() {
        clearCredentialWatchdog()
        cancelSignal?.cancel()
        cancelSignal = null
        // Only clear the ~50s yield lease on genuine finish — never while waiting for system credential UI.
        if (isFinishing && !waitingForSystemCredential) {
            DeviceAppLockOverlay.clearAuthYieldLease()
            if (!authCompletedSuccess) {
                DeviceAppLockOverlay.onExternalAuthResult(targetPkg, isAntiTamper, success = false, requestMasterFallback = false)
            }
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_TARGET_PKG = "extra_lock_auth_pkg"
        const val EXTRA_APP_LABEL = "extra_lock_auth_label"
        const val EXTRA_IS_ANTI_TAMPER = "extra_lock_auth_anti_tamper"
        private const val REQ_DEVICE_CREDENTIAL = 4107
        private const val CREDENTIAL_WAIT_TIMEOUT_MS = 45_000L
    }
}
