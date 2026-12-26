package com.example.floatingvolume

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import com.example.floatingvolume.gamehub.CrosshairOverlayController
import java.util.concurrent.Executors

/**
 * Full-screen TYPE_APPLICATION_OVERLAY shield for locked external apps & targeted Anti-Tamper Guard.
 *
 * Security invariants:
 * - FLAG_SECURE + FLAG_LAYOUT_IN_SCREEN + LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES (API 28+).
 * - Omits FLAG_NOT_FOCUSABLE & FLAG_ALT_FOCUSABLE_IM when soft keyboard / Back capture is active.
 * - External stealth blocks expose ZERO unlock prompts, ZERO bypass gestures, ZERO FERRITE branding.
 * - Both Close/OK and Back key on Stealth Block release AudioGuard, remove overlay, call GLOBAL_ACTION_HOME,
 *   and optionally run validated am force-stop via DaemonTransportClient (when active).
 */
class DeviceAppLockOverlay(
    private val context: Context,
    private val manager: AppLockManager,
    private val audioGuard: AudioGuard,
    private val onPerformHome: () -> Unit
) {
    private val uiHandler = Handler(Looper.getMainLooper())
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
    private val adbExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "FerriteStealthStop").apply { isDaemon = true }
    }

    private var container: KeyInterceptFrameLayout? = null
    private var backInvokedCallbackRef: Any? = null
    private var activeGateHandle: LockPromptViews.LockGateHandle? = null
    private var currentPkg: String = ""
    private var currentRule: AppLockManager.AppRule? = null
    private var currentIsAntiTamper: Boolean = false
    private var currentIsStealth: Boolean = false
    private var isYielded: Boolean = false

    private class KeyInterceptFrameLayout(
        context: Context,
        private val onBackKey: () -> Unit
    ) : FrameLayout(context) {
        init {
            filterTouchesWhenObscured = true
        }

        override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
            val obscured = (ev.flags and android.view.MotionEvent.FLAG_WINDOW_IS_OBSCURED) != 0 ||
                (ev.flags and android.view.MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED) != 0
            if (obscured) return false
            return super.dispatchTouchEvent(ev)
        }

        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                onBackKey()
                return true
            }
            return super.dispatchKeyEvent(event)
        }
    }

    init {
        activeInstance = this
    }

    fun isShowing(): Boolean = container != null
    fun getBlockedPackage(): String = currentPkg
    fun isAntiTamperShowing(): Boolean = container != null && currentIsAntiTamper

    private fun isDark(): Boolean {
        val prefs = FloatingVolumeService.openCanonicalPrefs(context)
        return prefs.getBoolean(FloatingVolumeService.KEY_DARK_THEME, true)
    }

    fun showForRule(rule: AppLockManager.AppRule, forceMasterFallback: Boolean = false) {
        uiHandler.post {
            if (!Settings.canDrawOverlays(context) || wm == null) return@post
            val isStealth = AppLockManager.isStealthMode(rule.protectionMode)
            if (container != null && currentPkg == rule.packageName && !currentIsAntiTamper && !forceMasterFallback) {
                if (isYielded && !isAuthYieldActiveNow()) {
                    setYielded(false)
                }
                return@post
            }
            removeOverlayViewOnly()
            currentPkg = rule.packageName
            currentRule = rule
            currentIsAntiTamper = false
            currentIsStealth = isStealth
            isYielded = false
            audioGuard.engage()
            runCatching { CrosshairOverlayController.hideTouchLock() }

            val needsKeyboardOrBack = true
            val root = KeyInterceptFrameLayout(context) { handleBackPressed() }
            if (isStealth) {
                val stealthTitle = if (rule.protectionMode == AppLockManager.ProtectionMode.STEALTH_FAKE_CRASH) {
                    AppLockManager.sanitizeStealthText(
                        rule.customTitle,
                        "Unfortunately, ${rule.appLabel} has stopped",
                        120
                    )
                } else {
                    AppLockManager.sanitizeStealthText(
                        rule.customTitle,
                        AppLockManager.DEFAULT_STEALTH_TITLE,
                        120
                    )
                }
                val stealthMsg = if (rule.protectionMode == AppLockManager.ProtectionMode.STEALTH_FAKE_CRASH) {
                    AppLockManager.sanitizeStealthText(
                        rule.customMessage,
                        "${rule.appLabel} keeps stopping.",
                        260
                    )
                } else {
                    AppLockManager.sanitizeStealthText(
                        rule.customMessage,
                        AppLockManager.DEFAULT_STEALTH_MESSAGE,
                        260
                    )
                }
                val btnLabel = AppLockManager.sanitizeStealthText(rule.customButtonLabel, "Close app", 32)
                // Strictly allowOwnerBypass = false (zero unlock buttons, zero hidden bypass, zero FERRITE branding).
                root.addView(
                    LockPromptViews.buildFakeCrashGateView(
                        context = context,
                        title = stealthTitle,
                        message = stealthMsg,
                        buttonLabel = btnLabel,
                        dark = isDark(),
                        allowOwnerBypass = false,
                        onCloseClicked = { handleStealthClose(rule) },
                        onOwnerBypass = null
                    )
                )
            } else if (rule.protectionMode == AppLockManager.ProtectionMode.BIOMETRIC_ONLY && !forceMasterFallback) {
                attachWindow(root, needsKeyboardOrBack)
                launchAuthTrampoline(rule.packageName, rule.appLabel, antiTamper = false)
                return@post
            } else {
                val useCustom = rule.protectionMode == AppLockManager.ProtectionMode.CUSTOM_PIN ||
                    rule.protectionMode == AppLockManager.ProtectionMode.CUSTOM_PASSWORD ||
                    rule.protectionMode == AppLockManager.ProtectionMode.CUSTOM_PATTERN
                val mode = if (useCustom && manager.hasAppCustomSecret(rule.packageName)) {
                    AppLockManager.getDefaultLockAuthModeForRule(rule)
                } else {
                    manager.getMasterMode()
                }
                val cfg = manager.getConfig()
                val handle = LockPromptViews.buildLockGateView(
                    context = context,
                    title = "${rule.appLabel} Locked",
                    subtitle = if (useCustom) "Enter app lock code" else "Enter FERRITE Master Lock",
                    mode = mode,
                    dark = isDark(),
                    scrambleKeypad = cfg.scrambleKeypad,
                    invisiblePattern = cfg.invisiblePattern,
                    showBiometricButton = cfg.biometricEnabled,
                    showCancelButton = true,
                    initialLockoutMs = manager.getRemainingLockoutMs(),
                    onSubmit = { candidate ->
                        manager.verifyAppSecretAsync(rule.packageName, candidate) { res ->
                            uiHandler.post {
                                when (res.status) {
                                    AppLockManager.VerifyStatus.MATCH_MASTER -> {
                                        manager.markAppUnlocked(rule.packageName)
                                        dismissAndReleaseAudio()
                                    }
                                    AppLockManager.VerifyStatus.LOCKED_OUT -> {
                                        activeGateHandle?.showLockout(res.remainingLockoutMs)
                                    }
                                    AppLockManager.VerifyStatus.BUSY -> Unit
                                    else -> {
                                        activeGateHandle?.showError("Incorrect code (${res.failedCount})")
                                    }
                                }
                            }
                        }
                    },
                    onRequestBiometric = {
                        launchAuthTrampoline(rule.packageName, rule.appLabel, antiTamper = false)
                    },
                    onCancel = {
                        dismissAndReleaseAudio()
                        onPerformHome()
                    }
                )
                activeGateHandle = handle
                root.addView(handle.root)
            }
            attachWindow(root, needsKeyboardOrBack)
        }
    }

    fun showAntiTamperGate(settingsPkg: String, forceMasterFallback: Boolean = false) {
        uiHandler.post {
            if (!Settings.canDrawOverlays(context) || wm == null) return@post
            if (container != null && currentIsAntiTamper && !forceMasterFallback) {
                if (isYielded && !isAuthYieldActiveNow()) {
                    setYielded(false)
                }
                return@post
            }
            removeOverlayViewOnly()
            currentPkg = settingsPkg
            currentRule = null
            currentIsAntiTamper = true
            currentIsStealth = false
            isYielded = false
            audioGuard.engage()
            runCatching { CrosshairOverlayController.hideTouchLock() }

            val root = KeyInterceptFrameLayout(context) {
                dismissAndReleaseAudio()
                onPerformHome()
            }
            val cfg = manager.getConfig()
            val handle = LockPromptViews.buildLockGateView(
                context = context,
                title = "Anti-Tamper Guard",
                subtitle = "Verify Master Lock to modify FERRITE Settings or Accessibility",
                mode = manager.getMasterMode(),
                dark = isDark(),
                scrambleKeypad = cfg.scrambleKeypad,
                invisiblePattern = cfg.invisiblePattern,
                showBiometricButton = cfg.biometricEnabled && !forceMasterFallback,
                showCancelButton = true,
                initialLockoutMs = manager.getRemainingLockoutMs(),
                onSubmit = { candidate ->
                    manager.verifyMasterOrDuressAsync(candidate, unlockAppOnMatch = false) { res ->
                        uiHandler.post {
                            when (res.status) {
                                AppLockManager.VerifyStatus.MATCH_MASTER -> {
                                    manager.grantAntiTamperGrace(60_000L)
                                    dismissAndReleaseAudio()
                                }
                                AppLockManager.VerifyStatus.LOCKED_OUT -> {
                                    activeGateHandle?.showLockout(res.remainingLockoutMs)
                                }
                                AppLockManager.VerifyStatus.BUSY -> Unit
                                else -> {
                                    activeGateHandle?.showError("Incorrect Master Lock (${res.failedCount})")
                                }
                            }
                        }
                    }
                },
                onRequestBiometric = {
                    launchAuthTrampoline(settingsPkg, "FERRITE Settings", antiTamper = true)
                },
                onCancel = {
                    dismissAndReleaseAudio()
                    onPerformHome()
                }
            )
            activeGateHandle = handle
            root.addView(handle.root)
            attachWindow(root, needsFocusForImeAndBack = true)
        }
    }

    private fun attachWindow(root: KeyInterceptFrameLayout, needsFocusForImeAndBack: Boolean) {
        var flags = WindowManager.LayoutParams.FLAG_SECURE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        if (!needsFocusForImeAndBack) {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        // Explicitly omit FLAG_ALT_FOCUSABLE_IM so soft keyboard stays usable for password entry.
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            PixelFormat.OPAQUE
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            softInputMode = FerritePlatformCompat.overlaySoftInputModeCompat()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        runCatching {
            wm?.addView(root, lp)
            container = root
            registerOverlayBackCallbackApi33(root)
            notifyShieldVisibilityChanged(true)
        }
    }

    private fun registerOverlayBackCallbackApi33(view: View) {
        unregisterOverlayBackCallbackApi33(view)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                val dispatcher = view.findOnBackInvokedDispatcher() ?: return@runCatching
                val cb = android.window.OnBackInvokedCallback { handleBackPressed() }
                dispatcher.registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                    cb
                )
                backInvokedCallbackRef = cb
            }
        }
    }

    private fun unregisterOverlayBackCallbackApi33(view: View?) {
        val cb = backInvokedCallbackRef ?: return
        backInvokedCallbackRef = null
        if (view != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                (cb as? android.window.OnBackInvokedCallback)?.let {
                    view.findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(it)
                }
            }
        }
    }

    private fun handleBackPressed() {
        val rule = currentRule
        if (currentIsStealth && rule != null) {
            handleStealthClose(rule)
        } else {
            dismissAndReleaseAudio()
            onPerformHome()
        }
    }

    private fun handleStealthClose(rule: AppLockManager.AppRule) {
        dismissAndReleaseAudio()
        onPerformHome()
        if (rule.forceStopOnStealthClose) {
            val targetPkg = rule.packageName
            adbExecutor.execute {
                val prefs = FloatingVolumeService.openCanonicalPrefs(context)
                val client = DaemonTransportClient(context.applicationContext, prefs) { null }
                if (!client.isConnected()) return@execute
                val cmd = AppLockManager.buildSafeForceStopCommand(
                    pkgName = targetPkg,
                    ownPkg = context.packageName,
                    validator = { LocalAdbEngine.validatePackageName(it) },
                    quoter = { LocalAdbEngine.shellSingleQuote(it) }
                ) ?: return@execute
                runCatching { client.exec(command = cmd, timeoutMs = 4_000L) }
            }
        }
    }

    private fun launchAuthTrampoline(targetPkg: String, label: String, antiTamper: Boolean) {
        setYielded(true)
        val intent = Intent(context, LockAuthActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_HISTORY)
            putExtra(LockAuthActivity.EXTRA_TARGET_PKG, targetPkg)
            putExtra(LockAuthActivity.EXTRA_APP_LABEL, label)
            putExtra(LockAuthActivity.EXTRA_IS_ANTI_TAMPER, antiTamper)
        }
        runCatching { context.startActivity(intent) }
            .onFailure { setYielded(false) }
    }

    fun setYielded(yielded: Boolean) {
        uiHandler.post {
            isYielded = yielded
            container?.visibility = if (yielded) View.GONE else View.VISIBLE
        }
    }

    private fun handleAuthCallback(pkg: String, antiTamper: Boolean, success: Boolean, requestMasterFallback: Boolean) {
        uiHandler.post {
            if (success) {
                if (antiTamper) {
                    manager.grantAntiTamperGrace(60_000L)
                } else if (pkg.isNotBlank()) {
                    manager.markAppUnlocked(pkg)
                }
                dismissAndReleaseAudio()
            } else if (requestMasterFallback) {
                val rule = currentRule
                if (antiTamper) {
                    showAntiTamperGate(pkg.ifBlank { "com.android.settings" }, forceMasterFallback = true)
                } else if (rule != null) {
                    showForRule(rule, forceMasterFallback = true)
                } else {
                    setYielded(false)
                }
            } else {
                // Restore shield immediately on cancel/error/failure (AudioGuard stayed active).
                setYielded(false)
            }
        }
    }

    fun dismissAndReleaseAudio() {
        uiHandler.post {
            removeOverlayViewOnly()
            currentPkg = ""
            currentRule = null
            currentIsAntiTamper = false
            currentIsStealth = false
            isYielded = false
            audioGuard.release()
        }
    }

    private fun removeOverlayViewOnly() {
        activeGateHandle?.dispose()
        activeGateHandle = null
        val hadContainer = container != null
        container?.let { v ->
            unregisterOverlayBackCallbackApi33(v)
            runCatching { wm?.removeViewImmediate(v) }
        }
        container = null
        if (hadContainer) {
            notifyShieldVisibilityChanged(false)
        }
    }

    fun destroy() {
        if (activeInstance === this) activeInstance = null
        dismissAndReleaseAudio()
        runCatching { adbExecutor.shutdownNow() }
    }

    companion object {
        const val AUTH_YIELD_LEASE_MS = 50_000L

        @Volatile
        private var activeInstance: DeviceAppLockOverlay? = null

        @Volatile
        private var authYieldSetElapsedMs: Long = 0L

        @Volatile
        private var authYieldUntilElapsedMs: Long = 0L

        @Volatile
        var authActivityActive: Boolean = false
            private set

        /** Pure-JVM testable monotonic lease check (~50s window, reboot-safe). */
        fun isAuthYieldActive(nowElapsedMs: Long, setElapsedMs: Long, leaseUntilElapsedMs: Long): Boolean {
            if (leaseUntilElapsedMs <= 0L) return false
            if (setElapsedMs > 0L && nowElapsedMs < setElapsedMs) return false // Reboot jumped clock backward
            return nowElapsedMs < leaseUntilElapsedMs && (leaseUntilElapsedMs - nowElapsedMs) <= (AUTH_YIELD_LEASE_MS + 15_000L)
        }

        fun isAuthYieldActiveNow(): Boolean {
            val now = android.os.SystemClock.elapsedRealtime()
            val active = isAuthYieldActive(now, authYieldSetElapsedMs, authYieldUntilElapsedMs)
            if (!active && authActivityActive) {
                authActivityActive = false
                authYieldSetElapsedMs = 0L
                authYieldUntilElapsedMs = 0L
            }
            return active
        }

        fun beginAuthYieldLease(leaseMs: Long = AUTH_YIELD_LEASE_MS) {
            val now = android.os.SystemClock.elapsedRealtime()
            val bounded = leaseMs.coerceIn(10_000L, 60_000L)
            authYieldSetElapsedMs = now
            authYieldUntilElapsedMs = now + bounded
            authActivityActive = true
            activeInstance?.setYielded(true)
        }

        fun clearAuthYieldLease() {
            authYieldSetElapsedMs = 0L
            authYieldUntilElapsedMs = 0L
            authActivityActive = false
            activeInstance?.setYielded(false)
        }

        fun notifyAuthActivityActive(active: Boolean) {
            if (active) beginAuthYieldLease() else clearAuthYieldLease()
        }

        @Volatile
        private var shieldVisibleFlag: Boolean = false

        @Volatile
        private var audioGuardEngagedFlag: Boolean = false

        private val shieldListeners = java.util.concurrent.CopyOnWriteArraySet<(Boolean) -> Unit>()

        /** Returns true whenever DeviceAppLockOverlay OR AudioGuard is actively shielding the device. */
        fun isShieldOrAudioGuardActive(): Boolean = shieldVisibleFlag || audioGuardEngagedFlag

        fun addShieldVisibilityListener(listener: (Boolean) -> Unit) {
            shieldListeners.add(listener)
            if (isShieldOrAudioGuardActive()) {
                runCatching { listener(true) }
            }
        }

        fun removeShieldVisibilityListener(listener: (Boolean) -> Unit) {
            shieldListeners.remove(listener)
        }

        fun notifyShieldVisibilityChanged(active: Boolean) {
            val prev = isShieldOrAudioGuardActive()
            shieldVisibleFlag = active
            val next = isShieldOrAudioGuardActive()
            if (prev != next) {
                shieldListeners.forEach { l -> runCatching { l(next) } }
            }
        }

        fun notifyAudioGuardActive(active: Boolean) {
            val prev = isShieldOrAudioGuardActive()
            audioGuardEngagedFlag = active
            val next = isShieldOrAudioGuardActive()
            if (prev != next) {
                shieldListeners.forEach { l -> runCatching { l(next) } }
            }
        }

        fun onExternalAuthResult(
            targetPkg: String,
            isAntiTamper: Boolean,
            success: Boolean,
            requestMasterFallback: Boolean
        ) {
            activeInstance?.handleAuthCallback(targetPkg, isAntiTamper, success, requestMasterFallback)
        }
    }
}
