package com.example.floatingvolume

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.InputMethodManager
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class FloatingAccessibilityService : AccessibilityService() {

    private var appLockManager: AppLockManager? = null
    private var audioGuard: AudioGuard? = null
    private var deviceAppLockOverlay: DeviceAppLockOverlay? = null
    private var screenOffReceiverRegistered: Boolean = false
    private var cachedImePackages: Set<String> = emptySet()
    private var lastImeRefreshMs: Long = 0L
    private var lastSettingsNodeScanMs: Long = 0L

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                appLockManager?.handleDeviceScreenOff()
                DeviceAppLockOverlay.clearAuthYieldLease()
                deviceAppLockOverlay?.dismissAndReleaseAudio()
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        lastConnectedAtMs = System.currentTimeMillis()
        lastErrorCode = 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                val info = serviceInfo
                if (info != null) {
                    info.flags = info.flags or AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR
                    serviceInfo = info
                }
            }
        }
        initAppLockShield()
    }

    private fun initAppLockShield() {
        runCatching {
            val mgr = AppLockManager.getInstance(this)
            val guard = AudioGuard(this, mgr.getAudioGuardSnapshotFile())
            // Crash recovery: restore STREAM_MUSIC if prior service instance died while muted.
            guard.recoverIfNeeded()
            val overlay = DeviceAppLockOverlay(this, mgr, guard) {
                performGlobalAction(GLOBAL_ACTION_HOME)
            }
            appLockManager = mgr
            audioGuard = guard
            deviceAppLockOverlay = overlay
            registerScreenOffReceiverSafe()
        }
    }

    private fun registerScreenOffReceiverSafe() {
        if (screenOffReceiverRegistered) return
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenOffReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(screenOffReceiver, filter)
            }
            screenOffReceiverRegistered = true
        }
    }

    private fun unregisterScreenOffReceiverSafe() {
        if (!screenOffReceiverRegistered) return
        runCatching { unregisterReceiver(screenOffReceiver) }
        screenOffReceiverRegistered = false
    }

    private fun getKnownImePackages(): Set<String> {
        val now = System.currentTimeMillis()
        if (cachedImePackages.isNotEmpty() && now - lastImeRefreshMs < 60_000L) {
            return cachedImePackages
        }
        val pkgs = HashSet<String>()
        runCatching {
            val defaultIme = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
            if (!defaultIme.isNullOrBlank()) {
                ComponentName.unflattenFromString(defaultIme)?.packageName?.let { pkgs.add(it) }
            }
        }
        runCatching {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.enabledInputMethodList?.forEach { info ->
                if (!info.packageName.isNullOrBlank()) {
                    pkgs.add(info.packageName)
                }
            }
        }
        cachedImePackages = pkgs
        lastImeRefreshMs = now
        return pkgs
    }

    private fun isEventWindowIme(event: AccessibilityEvent?): Boolean {
        val winId = event?.windowId ?: return false
        return runCatching {
            val list = windows ?: return false
            list.any { it.id == winId && it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        }.getOrDefault(false)
    }

    private fun collectBoundedWindowText(maxNodes: Int = 40): String {
        val root = runCatching { rootInActiveWindow }.getOrNull() ?: return ""
        val sb = StringBuilder()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var visited = 0
        try {
            while (queue.isNotEmpty() && visited < maxNodes) {
                val node = queue.removeFirst()
                visited++
                node.text?.let { t ->
                    if (t.isNotBlank()) {
                        sb.append(t).append(' ')
                    }
                }
                node.contentDescription?.let { d ->
                    if (d.isNotBlank()) {
                        sb.append(d).append(' ')
                    }
                }
                val childCount = node.childCount
                for (i in 0 until childCount) {
                    if (queue.size + visited >= maxNodes) break
                    node.getChild(i)?.let { queue.add(it) }
                }
                if (node !== root) {
                    runCatching { node.recycle() }
                }
            }
        } finally {
            while (queue.isNotEmpty()) {
                val leftover = queue.removeFirst()
                if (leftover !== root) {
                    runCatching { leftover.recycle() }
                }
            }
            runCatching { root.recycle() }
        }
        return sb.toString()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkgName = event?.packageName?.toString()?.trim().orEmpty()
        val eventType = event?.eventType ?: return

        // Skip high-frequency non-navigation events for per-app locking (never throttle TYPE_WINDOW_STATE_CHANGED).
        val isWindowStateChanged = eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        val isContentChanged = eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        val isHighFreqSkipped = eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED ||
            eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
        val isSettingsEvt = pkgName.equals("com.android.settings", ignoreCase = true)
        val lockEventAction = AppLockManager.classifyAccessibilityEventForLock(
            isWindowStateChanged = isWindowStateChanged,
            isContentChanged = isContentChanged,
            isHighFreqScrollOrText = isHighFreqSkipped,
            isSettingsPackage = isSettingsEvt
        )

        if (lockEventAction != AppLockManager.LockEventAction.SKIP) {
            val isWindowIme = isEventWindowIme(event)
            val isYielded = DeviceAppLockOverlay.isAuthYieldActiveNow()
            val ignoredForShield = isYielded ||
                AppLockManager.isIgnoredForegroundWindow(pkgName, packageName, isWindowIme, getKnownImePackages())

            val mgr = appLockManager
            val overlay = deviceAppLockOverlay
            if (!ignoredForShield && mgr != null && overlay != null) {
                val cached = mgr.getCachedSnapshot()
                val isSettings = pkgName.equals("com.android.settings", ignoreCase = true)
                val suppressAntiTamperForCleaner = isSettings &&
                    isCacheCleanerTargetActive() &&
                    !cacheCleanerTargetPkg.equals(packageName, ignoreCase = true)
                if (!isSettings) {
                    if (isWindowStateChanged) {
                        mgr.clearAntiTamperGrace()
                    }
                } else if (!suppressAntiTamperForCleaner && cached.config.antiTamperEnabled && cached.configured) {
                    // Throttle ONLY expensive com.android.settings Anti-Tamper text scans.
                    val now = System.currentTimeMillis()
                    if (isWindowStateChanged || now - lastSettingsNodeScanMs >= 650L) {
                        lastSettingsNodeScanMs = now
                        val text = collectBoundedWindowText(40)
                        if (mgr.shouldShowAntiTamperPrompt(pkgName, text)) {
                            currentArbiterMode = AccessibilityMode.APP_LOCK_SHIELD
                            overlay.showAntiTamperGate(pkgName)
                            return
                        }
                    }
                }

                // Unthrottled per-app lock evaluation on every genuine TYPE_WINDOW_STATE_CHANGED.
                if (isWindowStateChanged) {
                    val activeBlocked = overlay.getBlockedPackage()
                    if (activeBlocked.isNotEmpty() && pkgName != activeBlocked) {
                        DeviceAppLockOverlay.clearAuthYieldLease()
                    }
                    val suppressRuleForCleaner = cacheCleanerModeActive.get() &&
                        cacheCleanerTargetPkg.isNotBlank() &&
                        pkgName.equals(cacheCleanerTargetPkg, ignoreCase = true) &&
                        !pkgName.equals(packageName, ignoreCase = true)
                    val rule = if (suppressRuleForCleaner) null else mgr.shouldInterceptPackage(pkgName)
                    if (rule != null) {
                        currentArbiterMode = AccessibilityMode.APP_LOCK_SHIELD
                        overlay.showForRule(rule)
                        return
                    } else if (overlay.isShowing() && pkgName != activeBlocked) {
                        overlay.dismissAndReleaseAudio()
                        currentArbiterMode = if (cacheCleanerModeActive.get()) AccessibilityMode.CACHE_CLEANER else AccessibilityMode.IDLE
                    }
                }
            }
        }

        // Skip interactive node snapshots whenever APP_LOCK_SHIELD or DeviceAppLockOverlay is active.
        val shieldBlockingAi = currentArbiterMode == AccessibilityMode.APP_LOCK_SHIELD ||
            deviceAppLockOverlay?.isShowing() == true ||
            DeviceAppLockOverlay.isShieldOrAudioGuardActive() ||
            AppLockManager.isDuressSessionActive()

        if (!shieldBlockingAi && pkgName.isNotBlank() && !ForegroundContextResolver.isIgnoredPackage(pkgName, packageName)) {
            lastForegroundPackage = pkgName
            if (isWindowStateChanged) {
                val now = System.currentTimeMillis()
                if (now - lastNonFerriteCacheAttemptMs >= 2_500L) {
                    lastNonFerriteCacheAttemptMs = now
                    runCatching {
                        val snap = inspectInteractiveNodes(packageName, 36)
                        if (snap.isNotEmpty()) {
                            lastNonFerriteSnapshot = snap
                            lastNonFerriteSnapshotPkg = pkgName
                            lastNonFerriteSnapshotMs = now
                            snapshotSequenceToken.incrementAndGet()
                        }
                    }
                }
            }
        }
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        cleanupResources()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        cleanupResources()
        super.onDestroy()
    }

    private fun cleanupResources() {
        cacheCleanerModeActive.set(false)
        unregisterScreenOffReceiverSafe()
        deviceAppLockOverlay?.destroy()
        deviceAppLockOverlay = null
        audioGuard?.release()
        audioGuard = null
        if (instance === this) {
            instance = null
        }
    }

    enum class AccessibilityMode {
        IDLE,
        CACHE_CLEANER,
        AI_AGENT,
        APP_LOCK_SHIELD
    }

    companion object {
        @Volatile
        var instance: FloatingAccessibilityService? = null

        @Volatile
        var lastConnectedAtMs: Long = 0L

        @Volatile
        var lastErrorCode: Int = 0

        @Volatile
        var lastForegroundPackage: String = ""

        @Volatile
        private var lastNonFerriteCacheAttemptMs: Long = 0L

        @Volatile
        private var lastNonFerriteSnapshot: List<IndexedUiNode> = emptyList()

        @Volatile
        private var lastNonFerriteSnapshotPkg: String = ""

        @Volatile
        private var lastNonFerriteSnapshotMs: Long = 0L

        private val snapshotSequenceToken = AtomicLong(0L)

        fun getSnapshotSequenceToken(): Long = snapshotSequenceToken.get()

        fun getActiveDisplayDensity(): Float {
            return runCatching { instance?.resources?.displayMetrics?.density ?: 1f }.getOrDefault(1f).coerceAtLeast(1f)
        }

        fun buildTreeFingerprint(
            pkgName: String,
            marks: List<AgentGroundingCore.UiMarkNode>,
            target: AgentGroundingCore.UiMarkNode? = null
        ): AgentGroundingCore.TreeFingerprint {
            val svc = instance
            val winId = runCatching { svc?.rootInActiveWindow?.windowId ?: -1 }.getOrDefault(-1)
            val dispId = Display.DEFAULT_DISPLAY
            val rotation = runCatching {
                val wm = svc?.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    svc?.display?.rotation ?: 0
                } else {
                    @Suppress("DEPRECATION")
                    wm?.defaultDisplay?.rotation ?: 0
                }
            }.getOrDefault(0)
            return AgentGroundingCore.TreeFingerprint(
                packageName = pkgName,
                windowId = winId,
                displayId = dispId,
                rotation = rotation,
                sequenceToken = snapshotSequenceToken.get(),
                nodeCount = marks.size,
                targetNodeHash = AgentGroundingCore.StaleTreeVerifier.computeTargetHash(target),
                treeStructuralHash = AgentGroundingCore.StaleTreeVerifier.computeStructuralHash(marks)
            )
        }

        fun getLastNonFerriteSnapshot(): Triple<List<IndexedUiNode>, String, Long> {
            return Triple(lastNonFerriteSnapshot, lastNonFerriteSnapshotPkg, lastNonFerriteSnapshotMs)
        }

        fun isConnected(): Boolean = instance != null

        fun isRunning(): Boolean = instance != null

        private val cacheCleanerModeActive = AtomicBoolean(false)

        @Volatile
        private var currentArbiterMode: AccessibilityMode = AccessibilityMode.IDLE

        @Volatile
        private var cacheCleanerTargetPkg: String = ""

        /**
         * Pure-JVM deterministic arbiter precedence:
         * APP_LOCK_SHIELD > CACHE_CLEANER (scoped to active target pkg) > AI_AGENT > IDLE.
         */
        fun resolveArbiterMode(
            shieldActive: Boolean,
            cacheCleanerActive: Boolean,
            aiAgentActive: Boolean
        ): AccessibilityMode = when {
            shieldActive -> AccessibilityMode.APP_LOCK_SHIELD
            cacheCleanerActive -> AccessibilityMode.CACHE_CLEANER
            aiAgentActive -> AccessibilityMode.AI_AGENT
            else -> AccessibilityMode.IDLE
        }

        /**
         * Returns true when AI Agent actions are allowed on [targetPkg].
         * Strictly denies interaction whenever shield is active, Duress mode is active, or package is locked/stealth.
         */
        fun canAiAgentInteract(
            mode: AccessibilityMode,
            targetPkg: String,
            blockedOrStealthPkgs: Set<String>,
            duressActive: Boolean
        ): Boolean {
            if (duressActive || mode == AccessibilityMode.APP_LOCK_SHIELD) return false
            if (mode == AccessibilityMode.CACHE_CLEANER) return false
            val clean = targetPkg.trim().lowercase(Locale.US)
            if (clean.isBlank()) return false
            return blockedOrStealthPkgs.none { it.trim().lowercase(Locale.US) == clean }
        }

        /**
         * Returns true when Anti-Tamper may be suppressed solely for Cache Cleaner's active target package.
         * Never suppresses Anti-Tamper for FERRITE's own package.
         */
        fun shouldSuppressAntiTamperForCleaner(
            cacheCleanerActive: Boolean,
            activeTargetPkg: String,
            ownPkg: String,
            eventPkg: String
        ): Boolean {
            if (!cacheCleanerActive) return false
            if (!eventPkg.equals("com.android.settings", ignoreCase = true)) return false
            val cleanTarget = activeTargetPkg.trim()
            if (cleanTarget.isBlank()) return false
            if (ownPkg.isNotBlank() && cleanTarget.equals(ownPkg, ignoreCase = true)) return false
            return true
        }

        fun getArbiterMode(): AccessibilityMode = currentArbiterMode

        fun isCacheCleanerTargetActive(): Boolean =
            cacheCleanerModeActive.get() && cacheCleanerTargetPkg.isNotBlank()

        fun setCacheCleanerTargetPackage(pkg: String) {
            cacheCleanerTargetPkg = pkg.trim()
        }

        fun clearCacheCleanerTargetPackage() {
            cacheCleanerTargetPkg = ""
        }

        fun tryAcquireCacheCleanerMode(): Boolean {
            if (currentArbiterMode == AccessibilityMode.APP_LOCK_SHIELD) return false
            val ok = cacheCleanerModeActive.compareAndSet(false, true)
            if (ok) {
                currentArbiterMode = AccessibilityMode.CACHE_CLEANER
            }
            return ok
        }

        fun releaseCacheCleanerMode() {
            cacheCleanerTargetPkg = ""
            cacheCleanerModeActive.set(false)
            if (currentArbiterMode == AccessibilityMode.CACHE_CLEANER) {
                currentArbiterMode = if (DeviceAppLockOverlay.isShieldOrAudioGuardActive()) {
                    AccessibilityMode.APP_LOCK_SHIELD
                } else {
                    AccessibilityMode.IDLE
                }
            }
        }

        fun isCacheCleanerModeActive(): Boolean = cacheCleanerModeActive.get()

        private fun isSettingsLikePackage(pkg: String?): Boolean {
            val p = pkg?.trim()?.lowercase(Locale.ROOT).orEmpty()
            return p.contains("settings") || p == "com.miui.securitycenter" || p == "com.oplus.safecenter" || p == "com.samsung.android.lool"
        }

        /**
         * Safe Accessibility step helper for CacheCleanerController.
         * Strictly delegates node matching and hard denylist enforcement to CacheCleanerController.
         */
        fun stepCacheCleanerUi(stage: Int): Int {
            val svc = instance ?: return CacheCleanerController.STEP_UNAVAILABLE
            if (!cacheCleanerModeActive.get()) return CacheCleanerController.STEP_UNAVAILABLE
            val root = try { svc.rootInActiveWindow } catch (_: Exception) { null } ?: return CacheCleanerController.STEP_WAIT
            val activePkg = root.packageName?.toString()
            if (!isSettingsLikePackage(activePkg)) return CacheCleanerController.STEP_WAIT

            val nodes = ArrayList<AccessibilityNodeInfo>(96)
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var visited = 0
            while (queue.isNotEmpty() && visited < 280) {
                val n = queue.removeFirst()
                visited++
                nodes.add(n)
                val count = runCatching { n.childCount }.getOrDefault(0)
                for (i in 0 until count) {
                    val child = runCatching { n.getChild(i) }.getOrNull() ?: continue
                    queue.add(child)
                }
            }

            fun clickNodeOrParent(node: AccessibilityNodeInfo): Boolean {
                var cur: AccessibilityNodeInfo? = node
                var hops = 0
                while (cur != null && hops < 4) {
                    if (CacheCleanerController.isDeniedNode(cur.text?.toString(), cur.contentDescription?.toString(), cur.viewIdResourceName)) {
                        return false
                    }
                    if (cur.isClickable && cur.isEnabled) {
                        val ok = runCatching { cur.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
                        if (ok) return true
                    }
                    cur = runCatching { cur.parent }.getOrNull()
                    hops++
                }
                return false
            }

            when (stage) {
                CacheCleanerController.STAGE_NEED_STORAGE -> {
                    for (n in nodes) {
                        if (!n.isVisibleToUser) continue
                        val t = n.text?.toString()
                        val d = n.contentDescription?.toString()
                        val id = n.viewIdResourceName
                        if (CacheCleanerController.isStorageEntryNode(t, d, id)) {
                            if (clickNodeOrParent(n)) return CacheCleanerController.STEP_OPENED_STORAGE
                        }
                    }
                    // Scroll down once on App Info to reveal Storage & cache row
                    for (n in nodes) {
                        if (n.isScrollable) {
                            val scrolled = runCatching { n.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) }.getOrDefault(false)
                            if (scrolled) return CacheCleanerController.STEP_SCROLLED
                        }
                    }
                    return CacheCleanerController.STEP_WAIT
                }
                CacheCleanerController.STAGE_NEED_CLEAR_CACHE -> {
                    for (n in nodes) {
                        if (!n.isVisibleToUser) continue
                        val decision = CacheCleanerController.classifyClearCacheCandidate(
                            text = n.text?.toString(),
                            contentDescription = n.contentDescription?.toString(),
                            viewIdResourceName = n.viewIdResourceName,
                            isEnabled = n.isEnabled
                        )
                        when (decision) {
                            CacheCleanerController.CacheNodeDecision.MATCH_SKIP_DISABLED -> {
                                return CacheCleanerController.STEP_SKIPPED_DISABLED
                            }
                            CacheCleanerController.CacheNodeDecision.MATCH_CLICK -> {
                                if (clickNodeOrParent(n)) return CacheCleanerController.STEP_CLICKED_CACHE
                            }
                            else -> Unit
                        }
                    }
                    return CacheCleanerController.STEP_WAIT
                }
                CacheCleanerController.STAGE_NEED_CONFIRM -> {
                    val dialogText = nodes.mapNotNull { n ->
                        if (!n.isVisibleToUser) null else n.text?.toString()?.takeIf { it.isNotBlank() }
                    }.joinToString(" ")
                    if (!CacheCleanerController.isCacheConfirmDialogSafe(dialogText)) {
                        return CacheCleanerController.STEP_WAIT
                    }
                    for (n in nodes) {
                        if (!n.isVisibleToUser || !n.isEnabled) continue
                        if (CacheCleanerController.isSafeConfirmButton(
                                buttonText = n.text?.toString(),
                                contentDescription = n.contentDescription?.toString(),
                                viewIdResourceName = n.viewIdResourceName,
                                dialogText = dialogText
                            )
                        ) {
                            if (clickNodeOrParent(n)) return CacheCleanerController.STEP_CONFIRMED_DIALOG
                        }
                    }
                    return CacheCleanerController.STEP_WAIT
                }
                else -> return CacheCleanerController.STEP_WAIT
            }
        }

        /**
         * Resolves the topmost real TYPE_APPLICATION foreground package, explicitly ignoring
         * TYPE_INPUT_METHOD windows (Gboard/Samsung/SwiftKey), system UI, own overlay package,
         * and Android launchers. Returns "" cleanly when Accessibility is off.
         */
        fun getForegroundPackageName(ownPackageName: String = ""): String {
            val svc = instance ?: return ""
            val ownPkg = ownPackageName.ifBlank { svc.packageName }

            // 1. Inspect AccessibilityWindowInfo stack to skip TYPE_INPUT_METHOD / system windows
            try {
                val windowList = svc.windows
                if (!windowList.isNullOrEmpty()) {
                    var fallbackAppPkg = ""
                    for (win in windowList) {
                        val wType = win.type
                        if (wType == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
                            wType == AccessibilityWindowInfo.TYPE_SYSTEM ||
                            wType == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
                        ) {
                            continue
                        }
                        if (wType == AccessibilityWindowInfo.TYPE_APPLICATION) {
                            val rootPkg = runCatching { win.root?.packageName?.toString()?.trim().orEmpty() }
                                .getOrDefault("")
                            if (rootPkg.isNotBlank() && !ForegroundContextResolver.isIgnoredPackage(rootPkg, ownPkg)) {
                                if (win.isActive || win.isFocused) return rootPkg
                                if (fallbackAppPkg.isBlank()) fallbackAppPkg = rootPkg
                            }
                        }
                    }
                    if (fallbackAppPkg.isNotBlank()) return fallbackAppPkg
                }
            } catch (_: Exception) {}

            // 2. Fallback to active root node if not IME/launcher/systemui
            val fromRoot = try {
                svc.rootInActiveWindow?.packageName?.toString()?.trim().orEmpty()
            } catch (_: Exception) {
                ""
            }
            if (fromRoot.isNotBlank() && !ForegroundContextResolver.isIgnoredPackage(fromRoot, ownPkg)) {
                return fromRoot
            }

            // 3. Fallback to last non-ignored foreground package
            val cached = lastForegroundPackage.trim()
            return if (cached.isNotBlank() && !ForegroundContextResolver.isIgnoredPackage(cached, ownPkg)) {
                cached
            } else ""
        }

        fun performGlobalActionSafe(globalAction: Int): Boolean {
            val svc = instance ?: return false
            return try {
                svc.performGlobalAction(globalAction)
            } catch (_: Exception) {
                false
            }
        }

        fun collectScreenUiSummary(maxNodes: Int = 36): List<String> {
            return collectFilteredScreenSummary(ignorePackage = "", maxDepth = 16, maxNodes = maxNodes.coerceIn(16, 120))
        }

        /**
         * Capped, noise-filtered Accessibility tree scan (max depth = 16, max visible nodes = 120).
         * Strips com.android.systemui, own overlay package, status-bar clock/battery/signal chrome,
         * and empty non-semantic containers. Always invoked off the main thread by ForegroundContextResolver.
         */
        fun collectFilteredScreenSummary(
            ignorePackage: String,
            maxDepth: Int = 16,
            maxNodes: Int = 120
        ): List<String> {
            val svc = instance ?: return emptyList()
            val root = try { svc.rootInActiveWindow } catch (_: Exception) { null } ?: return emptyList()
            val rootPkg = try { root.packageName?.toString()?.trim().orEmpty() } catch (_: Exception) { "" }
            if (rootPkg == "com.android.systemui" || (ignorePackage.isNotBlank() && rootPkg == ignorePackage)) {
                return emptyList()
            }

            val statusNoiseRx = Regex(
                """^(?:\d{1,2}:\d{2}(?:\s?[APap][Mm])?|\d{1,3}%|5G|4G|LTE|Wi-?Fi|Bluetooth|Silent|Vibrate|Charging|Battery.*)$""",
                RegexOption.IGNORE_CASE
            )
            val results = LinkedHashSet<String>()
            val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
            queue.add(root to 0)
            val bounds = Rect()
            var visited = 0
            val nodeCap = maxNodes.coerceIn(16, 120)
            val depthCap = maxDepth.coerceIn(4, 16)

            while (queue.isNotEmpty() && results.size < nodeCap && visited < 360) {
                val (node, depth) = queue.removeFirst()
                visited++
                try {
                    val pkgName = node.packageName?.toString()?.trim().orEmpty()
                    if (pkgName == "com.android.systemui" || (ignorePackage.isNotBlank() && pkgName == ignorePackage)) {
                        continue
                    }
                    if (node.isVisibleToUser) {
                        val txt = node.text?.toString()?.trim().orEmpty()
                        val desc = node.contentDescription?.toString()?.trim().orEmpty()
                        val label = txt.ifBlank { desc }
                        if (label.isNotBlank() && !statusNoiseRx.matches(label)) {
                            node.getBoundsInScreen(bounds)
                            val isTopStatusStrip = bounds.bottom in 1..92 && label.length <= 16
                            if (!isTopStatusStrip && (node.isClickable || node.isEditable || txt.length in 2..96)) {
                                val role = when {
                                    node.isEditable -> "Input"
                                    node.isClickable -> "Button"
                                    else -> "Text"
                                }
                                results.add("$role: ${label.take(72)}")
                            }
                        }
                    }
                    if (depth < depthCap) {
                        for (i in 0 until node.childCount) {
                            val child = node.getChild(i)
                            if (child != null) queue.add(child to (depth + 1))
                        }
                    }
                } catch (_: Exception) {}
            }
            return results.toList()
        }

        /**
         * Wave 2 Guard #1: Lightweight metadata snapshot for Indexed UI Automation [1..48].
         * NEVER holds raw AccessibilityNodeInfo references across confirmation dialogs.
         */
        data class IndexedUiNode(
            val index: Int,
            val label: String,
            val role: String,
            val left: Int,
            val top: Int,
            val right: Int,
            val bottom: Int,
            val isClickable: Boolean,
            val isEditable: Boolean,
            val isScrollable: Boolean,
            val viewIdResName: String,
            val packageName: String
        )

        /**
         * Wave 2 Guard #1: Collects up to 48 visible interactive UI controls with strict
         * node.isPassword redaction so password contents are NEVER exposed to the LLM.
         */
        fun inspectInteractiveNodes(ignorePackage: String, maxItems: Int = AgentGroundingCore.MAX_MARKS): List<IndexedUiNode> {
            val svc = instance ?: return emptyList()
            val root = try { svc.rootInActiveWindow } catch (_: Exception) { null } ?: return emptyList()
            val cap = maxItems.coerceIn(1, AgentGroundingCore.MAX_MARKS)
            val results = mutableListOf<IndexedUiNode>()
            val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
            queue.add(root to 0)
            val bounds = Rect()
            var visited = 0

            while (queue.isNotEmpty() && results.size < cap && visited < AgentGroundingCore.MAX_DFS_NODES) {
                val (node, depth) = queue.removeFirst()
                visited++
                try {
                    val pkgName = node.packageName?.toString()?.trim().orEmpty()
                    if (pkgName == "com.android.systemui" || (ignorePackage.isNotBlank() && pkgName == ignorePackage)) {
                        continue
                    }
                    if (node.isVisibleToUser && (node.isClickable || node.isEditable || node.isScrollable)) {
                        node.getBoundsInScreen(bounds)
                        if (!bounds.isEmpty && bounds.width() >= 12 && bounds.height() >= 12) {
                            // Guard #1 + v7.7 cleanLabel: strip OTP/email/URL/secrets, redact passwords, cap 96 chars
                            val rawLabel = if (node.isPassword) {
                                ""
                            } else {
                                val t = node.text?.toString()?.trim().orEmpty()
                                val d = node.contentDescription?.toString()?.trim().orEmpty()
                                val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                    node.hintText?.toString()?.trim().orEmpty()
                                } else ""
                                t.ifBlank { d.ifBlank { hint.ifBlank { node.className?.toString()?.substringAfterLast('.') ?: "Control" } } }
                            }
                            val safeLabel = AgentGroundingCore.cleanLabel(rawLabel, isPassword = node.isPassword)
                            val role = when {
                                node.isPassword -> "PasswordField"
                                node.isEditable -> "Input"
                                node.isClickable -> "Button"
                                else -> "ScrollArea"
                            }
                            val resId = node.viewIdResourceName?.trim().orEmpty()
                            results.add(
                                IndexedUiNode(
                                    index = results.size + 1,
                                    label = safeLabel,
                                    role = role,
                                    left = bounds.left,
                                    top = bounds.top,
                                    right = bounds.right,
                                    bottom = bounds.bottom,
                                    isClickable = node.isClickable,
                                    isEditable = node.isEditable,
                                    isScrollable = node.isScrollable,
                                    viewIdResName = resId,
                                    packageName = pkgName
                                )
                            )
                        }
                    }
                    if (depth < 16) {
                        for (i in 0 until node.childCount) {
                            val child = node.getChild(i)
                            if (child != null) queue.add(child to (depth + 1))
                        }
                    }
                } catch (_: Exception) {}
            }
            if (results.isNotEmpty()) {
                val firstPkg = results.firstOrNull()?.packageName.orEmpty()
                if (firstPkg.isNotBlank() && firstPkg != ignorePackage) {
                    lastNonFerriteSnapshot = results.toList()
                    lastNonFerriteSnapshotPkg = firstPkg
                    lastNonFerriteSnapshotMs = System.currentTimeMillis()
                    snapshotSequenceToken.incrementAndGet()
                }
            }
            return results
        }

        /**
         * Wave 2 Guard #1: Re-resolves a fresh AccessibilityNodeInfo at execution time from lightweight
         * IndexedUiNode metadata and falls back to dispatchGesture coordinates cleanly.
         */
        fun tapIndexedNodeFresh(target: IndexedUiNode): Boolean {
            if (cacheCleanerModeActive.get()) return false
            val fresh = resolveFreshNodeForMetadata(target)
            if (fresh != null) {
                var clickable: AccessibilityNodeInfo? = fresh
                var hops = 0
                while (clickable != null && !clickable.isClickable && hops < 4) {
                    clickable = clickable.parent
                    hops++
                }
                if (clickable != null && clickable.isClickable) {
                    val ok = runCatching { clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK) }.getOrDefault(false)
                    if (ok) return true
                }
                val r = Rect()
                fresh.getBoundsInScreen(r)
                if (!r.isEmpty) {
                    return tapAtCoordinates(r.centerX().toFloat(), r.centerY().toFloat())
                }
            }
            val cx = (target.left + target.right) / 2f
            val cy = (target.top + target.bottom) / 2f
            return if (cx > 0f && cy > 0f) tapAtCoordinates(cx, cy) else false
        }

        /**
         * v7.7 4-level typing cascade on a freshly resolved editable node:
         * 1) ACTION_SET_TEXT + cursor restore + node.refresh() read-back via TypedTextMatcher
         * 2) API 33+ AccessibilityService.inputMethod commitText(text, 1, null)
         * 3) Clipboard ACTION_PASTE — HARD BANNED on passwords, password inputTypes, or secrets/PAN
         * (Level 4 shell input text ASCII-only fallback is handled at the AgentToolEngine layer.)
         */
        private fun applyTypingCascadeToNode(
            svc: FloatingAccessibilityService,
            node: AccessibilityNodeInfo,
            text: String,
            forcePassword: Boolean = false
        ): Boolean {
            val isPw = forcePassword || node.isPassword
            val inputTypeVal = runCatching { node.inputType }.getOrDefault(0)
            val steps = TypingCascadePolicy.planCascade(
                text = text,
                isPassword = isPw,
                inputType = inputTypeVal,
                apiLevel = Build.VERSION.SDK_INT,
                shellAvailable = false
            )
            runCatching { node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
            for (step in steps) {
                when (step) {
                    TypingCascadePolicy.TypingLevel.SET_TEXT -> {
                        val setArgs = Bundle().apply {
                            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                        }
                        val dispatched = runCatching {
                            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs)
                        }.getOrDefault(false)
                        if (dispatched) {
                            val selArgs = Bundle().apply {
                                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, text.length)
                                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, text.length)
                            }
                            runCatching { node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs) }
                            val refreshed = runCatching { node.refresh() }.getOrDefault(false)
                            val readBack = if (refreshed) node.text?.toString() else null
                            if (readBack == null || TypedTextMatcher.isAcceptable(TypedTextMatcher.compare(text, readBack, isPw))) {
                                return true
                            }
                        }
                    }
                    TypingCascadePolicy.TypingLevel.IME_COMMIT -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            val committed = runCatching {
                                val ic = svc.inputMethod?.currentInputConnection
                                if (ic != null) {
                                    ic.commitText(text, 1, null)
                                    true
                                } else {
                                    false
                                }
                            }.getOrDefault(false)
                            if (committed) return true
                        }
                    }
                    TypingCascadePolicy.TypingLevel.CLIPBOARD_PASTE -> {
                        if (!TypingCascadePolicy.isClipboardBanned(text, isPw, inputTypeVal)) {
                            val pasted = runCatching {
                                val cm = svc.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                if (cm != null) {
                                    cm.setPrimaryClip(ClipData.newPlainText("Ferrite Input", text))
                                    node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                                } else {
                                    false
                                }
                            }.getOrDefault(false)
                            if (pasted) return true
                        }
                    }
                    TypingCascadePolicy.TypingLevel.SHELL_INPUT_TEXT -> Unit
                }
            }
            return false
        }

        fun typeIntoIndexedNodeFresh(target: IndexedUiNode, text: String): Boolean {
            if (cacheCleanerModeActive.get()) return false
            val svc = instance ?: return false
            val isPwTarget = target.role == "PasswordField"
            val fresh = resolveFreshNodeForMetadata(target)
            if (fresh != null && fresh.isEditable) {
                if (applyTypingCascadeToNode(svc, fresh, text, forcePassword = isPwTarget)) return true
            }
            // Fallback: tap bounds to focus then run cascade on focused input
            val cx = (target.left + target.right) / 2f
            val cy = (target.top + target.bottom) / 2f
            if (cx > 0f && cy > 0f) {
                tapAtCoordinates(cx, cy)
            }
            return typeTextIntoFocused(text, forcePassword = isPwTarget)
        }

        private fun resolveFreshNodeForMetadata(target: IndexedUiNode): AccessibilityNodeInfo? {
            val svc = instance ?: return null
            val root = try { svc.rootInActiveWindow } catch (_: Exception) { null } ?: return null
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            val bounds = Rect()
            var bestFallback: AccessibilityNodeInfo? = null
            var visited = 0
            while (queue.isNotEmpty() && visited < 420) {
                val node = queue.removeFirst()
                visited++
                try {
                    if (node.isVisibleToUser) {
                        node.getBoundsInScreen(bounds)
                        val sameBounds = kotlin.math.abs(bounds.centerX() - (target.left + target.right) / 2) <= 36 &&
                            kotlin.math.abs(bounds.centerY() - (target.top + target.bottom) / 2) <= 36
                        val resId = node.viewIdResourceName?.trim().orEmpty()
                        val txt = if (node.isPassword) "[REDACTED_PASSWORD]" else {
                            node.text?.toString()?.trim().orEmpty()
                                .ifBlank { node.contentDescription?.toString()?.trim().orEmpty() }
                        }
                        if (sameBounds && (target.viewIdResName.isNotBlank() && resId == target.viewIdResName)) {
                            return node
                        }
                        if (sameBounds && txt.equals(target.label, ignoreCase = true)) {
                            return node
                        }
                        if (sameBounds && bestFallback == null && (node.isClickable || node.isEditable)) {
                            bestFallback = node
                        }
                    }
                    for (i in 0 until node.childCount) {
                        val child = node.getChild(i)
                        if (child != null) queue.add(child)
                    }
                } catch (_: Exception) {}
            }
            return bestFallback
        }

        fun tapNodeByText(query: String): Boolean {
            if (cacheCleanerModeActive.get()) return false
            val svc = instance ?: return false
            val root = try { svc.rootInActiveWindow } catch (_: Exception) { null } ?: return false
            val target = query.trim().lowercase(Locale.US)
            if (target.isBlank()) return false

            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var matchedNode: AccessibilityNodeInfo? = null
            var visited = 0
            while (queue.isNotEmpty() && visited < 260) {
                val node = queue.removeFirst()
                visited++
                try {
                    if (node.isVisibleToUser) {
                        val txt = node.text?.toString()?.trim()?.lowercase(Locale.US).orEmpty()
                        val desc = node.contentDescription?.toString()?.trim()?.lowercase(Locale.US).orEmpty()
                        if (txt == target || desc == target) {
                            matchedNode = node
                            break
                        }
                        if (matchedNode == null && (txt.contains(target) || desc.contains(target))) {
                            matchedNode = node
                        }
                    }
                    for (i in 0 until node.childCount) {
                        val child = node.getChild(i)
                        if (child != null) queue.add(child)
                    }
                } catch (_: Exception) {}
            }

            val hit = matchedNode ?: return false
            var clickable: AccessibilityNodeInfo? = hit
            var depth = 0
            while (clickable != null && !clickable.isClickable && depth < 5) {
                clickable = clickable.parent
                depth++
            }
            if (clickable != null && clickable.isClickable) {
                val clicked = try {
                    clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                } catch (_: Exception) {
                    false
                }
                if (clicked) return true
            }
            val r = Rect()
            hit.getBoundsInScreen(r)
            return if (!r.isEmpty) {
                tapAtCoordinates(r.centerX().toFloat(), r.centerY().toFloat())
            } else {
                false
            }
        }

        fun tapAtCoordinates(x: Float, y: Float): Boolean {
            val svc = instance ?: return false
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
            return try {
                val path = Path().apply { moveTo(x, y) }
                val gesture = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0L, 65L))
                    .build()
                svc.dispatchGesture(gesture, null, null)
            } catch (_: Exception) {
                false
            }
        }

        fun scrollScreen(direction: String): Boolean {
            if (cacheCleanerModeActive.get()) return false
            val svc = instance ?: return false
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
            return try {
                val wm = svc.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
                val (sw, sh) = if (wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val b = wm.currentWindowMetrics.bounds
                    (if (b.width() > 0) b.width().toFloat() else 1080f) to
                        (if (b.height() > 0) b.height().toFloat() else 2200f)
                } else {
                    val dm = DisplayMetrics()
                    @Suppress("DEPRECATION")
                    wm?.defaultDisplay?.getRealMetrics(dm)
                    (if (dm.widthPixels > 0) dm.widthPixels.toFloat() else 1080f) to
                        (if (dm.heightPixels > 0) dm.heightPixels.toFloat() else 2200f)
                }
                val path = Path()
                when (direction.trim().lowercase(Locale.US)) {
                    "up" -> {
                        path.moveTo(sw * 0.5f, sh * 0.30f)
                        path.lineTo(sw * 0.5f, sh * 0.74f)
                    }
                    "left" -> {
                        path.moveTo(sw * 0.78f, sh * 0.5f)
                        path.lineTo(sw * 0.22f, sh * 0.5f)
                    }
                    "right" -> {
                        path.moveTo(sw * 0.22f, sh * 0.5f)
                        path.lineTo(sw * 0.78f, sh * 0.5f)
                    }
                    else -> {
                        path.moveTo(sw * 0.5f, sh * 0.74f)
                        path.lineTo(sw * 0.5f, sh * 0.28f)
                    }
                }
                val gesture = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0L, 320L))
                    .build()
                svc.dispatchGesture(gesture, null, null)
            } catch (_: Exception) {
                false
            }
        }

        fun typeTextIntoFocused(text: String, forcePassword: Boolean = false): Boolean {
            val svc = instance ?: return false
            val root = try { svc.rootInActiveWindow } catch (_: Exception) { null } ?: return false
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?: findFirstEditableNode(root)
                ?: return false
            return applyTypingCascadeToNode(svc, focused, text, forcePassword = forcePassword)
        }

        private fun findFirstEditableNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var visited = 0
            while (queue.isNotEmpty() && visited < 180) {
                val node = queue.removeFirst()
                visited++
                try {
                    if (node.isVisibleToUser && node.isEditable) return node
                    for (i in 0 until node.childCount) {
                        val child = node.getChild(i)
                        if (child != null) queue.add(child)
                    }
                } catch (_: Exception) {}
            }
            return null
        }

        fun captureScreenBitmap(onResult: (Bitmap?) -> Unit): Boolean {
            return captureScreenBitmapWithStatus { bmp, _ -> onResult(bmp) }
        }

        fun captureScreenBitmapWithStatus(onResult: (Bitmap?, Int) -> Unit): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
            val svc = instance ?: return false
            return try {
                svc.takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    svc.mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            try {
                                val hwBmp = Bitmap.wrapHardwareBuffer(
                                    screenshot.hardwareBuffer,
                                    screenshot.colorSpace
                                )
                                val softBmp = hwBmp?.copy(Bitmap.Config.ARGB_8888, false)
                                hwBmp?.recycle()
                                screenshot.hardwareBuffer.close()
                                if (softBmp != null) {
                                    lastErrorCode = 0
                                    onResult(softBmp, 0)
                                } else {
                                    lastErrorCode = -1
                                    onResult(null, -1)
                                }
                            } catch (_: Exception) {
                                try {
                                    screenshot.hardwareBuffer.close()
                                } catch (_: Exception) {}
                                lastErrorCode = -1
                                onResult(null, -1)
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            lastErrorCode = errorCode
                            onResult(null, errorCode)
                        }
                    }
                )
                true
            } catch (_: Exception) {
                lastErrorCode = -1
                false
            }
        }

        @Suppress("DEPRECATION")
        fun performNavAction(context: Context, actionId: String): Boolean {
            val svc = instance ?: return false
            val globalAction = when (actionId) {
                FloatingVolumeService.ACTION_ID_BACK -> GLOBAL_ACTION_BACK
                FloatingVolumeService.ACTION_ID_HOME -> GLOBAL_ACTION_HOME
                FloatingVolumeService.ACTION_ID_RECENTS -> GLOBAL_ACTION_RECENTS
                FloatingVolumeService.ACTION_ID_SPLIT_SCREEN -> GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN
                FloatingVolumeService.ACTION_ID_LOCK_SCREEN -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        GLOBAL_ACTION_LOCK_SCREEN
                    } else {
                        return false
                    }
                }
                FloatingVolumeService.ACTION_ID_SCREENSHOT -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        GLOBAL_ACTION_TAKE_SCREENSHOT
                    } else {
                        return false
                    }
                }
                else -> return false
            }
            return try {
                svc.performGlobalAction(globalAction)
            } catch (_: Exception) {
                false
            }
        }
    }
}
