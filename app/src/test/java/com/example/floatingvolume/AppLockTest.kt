package com.example.floatingvolume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.SecureRandom

class AppLockTest {

    @Test
    fun pbkdf2Derivation_usesUniqueSaltsAndConstantTimeVerify() {
        val a = AppLockManager.deriveSecretRecord("2580", AppLockManager.LockAuthMode.PIN, iterations = 2_000)
        val b = AppLockManager.deriveSecretRecord("2580", AppLockManager.LockAuthMode.PIN, iterations = 2_000)
        assertNotEquals("Each secret record must get a fresh random salt", a.saltBase64, b.saltBase64)
        assertNotEquals(a.hashBase64, b.hashBase64)
        assertTrue(AppLockManager.verifySecretRecord("2580", a))
        assertTrue(AppLockManager.verifySecretRecord("2580", b))
        assertFalse(AppLockManager.verifySecretRecord("2581", a))
    }

    @Test
    fun scrambledKeypad_containsEveryDigitExactlyOnce() {
        val rng = SecureRandom()
        val samples = (0 until 5).map { AppLockManager.buildScrambledKeypadDigits(rng) }
        samples.forEach { digits ->
            assertEquals(10, digits.size)
            assertEquals((0..9).toSet(), digits.toSet())
        }
        assertTrue("Expected scrambled keypad to produce varying permutations", samples.distinct().size >= 2)
    }

    @Test
    fun patternNormalization_autoFillsMidpointsAndRejectsShortPaths() {
        assertNull(AppLockManager.normalizeAndValidatePattern(listOf(0, 1, 2)))
        assertNull(AppLockManager.normalizeAndValidatePattern(listOf(0, 9, 1, 2)))
        val normalized = AppLockManager.normalizeAndValidatePattern(listOf(0, 2, 8))
        assertNotNull(normalized)
        assertEquals(listOf(0, 1, 2, 5, 8), normalized)
        assertEquals("0,1,2,5,8", AppLockManager.encodePattern(normalized!!))
    }

    @Test
    fun lockoutCurve_andRebootSafeMonotonicClamping() {
        assertEquals(0L, AppLockManager.computeLockoutDurationMs(4))
        assertEquals(30_000L, AppLockManager.computeLockoutDurationMs(5))
        assertEquals(120_000L, AppLockManager.computeLockoutDurationMs(10))
        assertEquals(600_000L, AppLockManager.computeLockoutDurationMs(15))
        assertEquals(600_000L, AppLockManager.computeLockoutDurationMs(22))

        // Normal countdown
        assertEquals(20_000L, AppLockManager.computeRemainingLockoutMs(110_000L, 100_000L, 130_000L))
        // Reboot occurred (elapsedRealtime jumped backward below lockoutSetElapsedMs) -> clears cleanly
        assertEquals(0L, AppLockManager.computeRemainingLockoutMs(5_000L, 500_000L, 530_000L))
        // Corrupt oversized duration -> clamped strictly to 10 min max
        assertEquals(AppLockManager.MAX_LOCKOUT_MS, AppLockManager.computeRemainingLockoutMs(1_000L, 1_000L, 999_999_999L))
        // Expired
        assertEquals(0L, AppLockManager.computeRemainingLockoutMs(200_000L, 100_000L, 130_000L))
    }

    @Test
    fun attemptLog_redactsSecretsAndCapsAtFiftyEntries() {
        var log = emptyList<AppLockManager.AttemptLogEntry>()
        for (i in 1..65) {
            log = AppLockManager.appendRedactedLogEntry(
                log,
                AppLockManager.AttemptLogEntry(
                    timestampMs = i.toLong(),
                    scopePkg = "ferrite",
                    methodLabel = "pin=123456 attempt $i",
                    outcome = AppLockManager.LockOutcome.FAILED
                )
            )
        }
        assertEquals(50, log.size)
        assertTrue(log.all { !it.methodLabel.contains("123456") })
        assertTrue(log.last().timestampMs == 65L)
    }

    @Test
    fun pathExclusion_andCriticalSystemBlocklist() {
        assertTrue(AppLockManager.isExcludedPath("/data/user/0/dev.ferrite/no_backup/app_lock/secrets.json"))
        assertTrue(AppLockManager.isExcludedPath("C:\\app\\no_backup\\app_lock\\config.json"))
        assertTrue(AppLockManager.isExcludedPath("app_lock"))
        assertFalse(AppLockManager.isExcludedPath("/data/user/0/dev.ferrite/files/models/gemma.gguf"))

        assertTrue(AppLockManager.isCriticalSystemPackage("com.android.systemui", "dev.ferrite"))
        assertTrue(AppLockManager.isCriticalSystemPackage("dev.ferrite", "dev.ferrite"))
        assertTrue(AppLockManager.isCriticalSystemPackage("com.google.android.dialer", "dev.ferrite"))
        assertFalse(AppLockManager.isCriticalSystemPackage("com.example.notes", "dev.ferrite"))
    }

    @Test
    fun duressDecoyMode_isStrictlyNonDestructive() {
        val tempDir: File = Files.createTempDirectory("ferrite_applock_test").toFile()
        var nowElapsed = 10_000L
        val mgr = AppLockManager(
            storageDir = tempDir,
            ownPackage = "dev.ferrite",
            elapsedClock = { nowElapsed },
            wallClock = { 1_700_000_000_000L }
        )
        try {
            assertTrue(mgr.setMasterSecretSync("4826", AppLockManager.LockAuthMode.PIN))
            assertTrue(mgr.setDuressSecretSync("1357", AppLockManager.LockAuthMode.PIN))
            // Duress must reject matching Master secret
            assertFalse(mgr.setDuressSecretSync("4826", AppLockManager.LockAuthMode.PIN))

            val secretsBefore = File(tempDir, AppLockManager.FILE_SECRETS).readText()
            val configBefore = File(tempDir, AppLockManager.FILE_CONFIG).readText()

            mgr.lockNow()
            assertTrue(mgr.isAppLocked)
            val res = mgr.verifyMasterOrDuressSync("1357")
            assertEquals(AppLockManager.VerifyStatus.MATCH_DURESS, res.status)
            assertTrue(mgr.duressSessionActive)
            assertTrue(mgr.getAttemptLog().isEmpty())

            // Every mutating operation MUST fail cleanly without altering disk in Duress mode
            assertFalse(mgr.updatePolicy { it.copy(scrambleKeypad = true) })
            assertFalse(mgr.setMasterSecretSync("9999", AppLockManager.LockAuthMode.PIN))
            assertFalse(mgr.setDuressSecretSync("7777", AppLockManager.LockAuthMode.PIN))
            assertFalse(mgr.disableMasterLock())
            assertFalse(mgr.removeDuressSecret())
            assertFalse(mgr.clearAttemptLog())

            assertEquals(secretsBefore, File(tempDir, AppLockManager.FILE_SECRETS).readText())
            assertEquals(configBefore, File(tempDir, AppLockManager.FILE_CONFIG).readText())

            // Exiting duress restores real lock and Master secret still verifies
            mgr.exitDuressAndLock()
            assertFalse(mgr.duressSessionActive)
            assertTrue(mgr.isAppLocked)
            assertEquals(AppLockManager.VerifyStatus.MATCH_MASTER, mgr.verifyMasterOrDuressSync("4826").status)
            assertFalse(mgr.isAppLocked)

            // Reboot-safe lockout check on live instance
            for (i in 1..5) {
                mgr.verifyMasterOrDuressSync("0000")
            }
            assertTrue(mgr.getRemainingLockoutMs() > 0L)
            nowElapsed = 100L // simulate reboot resetting elapsedRealtime backward
            assertEquals(0L, mgr.getRemainingLockoutMs())
        } finally {
            mgr.shutdownExecutorForTests()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun ignoredForegroundWindow_blocksImeSystemUiAndOwnPkg() {
        val imes = setOf("com.google.android.inputmethod.latin", "com.samsung.android.honeyboard")
        assertTrue(AppLockManager.isIgnoredForegroundWindow("com.example.chat", "dev.ferrite", windowTypeIsIme = true, imePackages = imes))
        assertTrue(AppLockManager.isIgnoredForegroundWindow("com.google.android.inputmethod.latin", "dev.ferrite", windowTypeIsIme = false, imePackages = imes))
        assertTrue(AppLockManager.isIgnoredForegroundWindow("com.android.systemui", "dev.ferrite", windowTypeIsIme = false, imePackages = imes))
        assertTrue(AppLockManager.isIgnoredForegroundWindow("dev.ferrite", "dev.ferrite", windowTypeIsIme = false, imePackages = imes))
        assertFalse(AppLockManager.isIgnoredForegroundWindow("com.example.gallery", "dev.ferrite", windowTypeIsIme = false, imePackages = imes))
    }

    @Test
    fun antiTamperMatcherAndGrace_targetsOnlyFerriteSettingsScreens() {
        assertTrue(AppLockManager.isTargetedAntiTamperScreen("com.android.settings", "App info FERRITE Force stop Uninstall", "dev.ferrite"))
        assertTrue(AppLockManager.isTargetedAntiTamperScreen("com.android.settings", "Accessibility Use FERRITE turn off", "dev.ferrite"))
        assertFalse(AppLockManager.isTargetedAntiTamperScreen("com.android.settings", "Wi-Fi Connected 5GHz", "dev.ferrite"))
        assertFalse(AppLockManager.isTargetedAntiTamperScreen("com.android.settings", "Display Brightness Battery Saver", "dev.ferrite"))
        assertFalse(AppLockManager.isTargetedAntiTamperScreen("com.example.notes", "App info FERRITE Force stop", "dev.ferrite"))

        assertTrue(AppLockManager.isAntiTamperGraceActive(nowElapsedMs = 20_000L, setElapsedMs = 10_000L, untilElapsedMs = 70_000L))
        assertFalse(AppLockManager.isAntiTamperGraceActive(nowElapsedMs = 75_000L, setElapsedMs = 10_000L, untilElapsedMs = 70_000L))
        assertFalse(AppLockManager.isAntiTamperGraceActive(nowElapsedMs = 5_000L, setElapsedMs = 10_000L, untilElapsedMs = 70_000L))
    }

    @Test
    fun audioGuardStateMachine_isIdempotentStreamMusicOnlyAndRoundTripsJson() {
        val sm = AudioGuard.StateMachine()
        val first = sm.engage(currentMuted = false, currentVolume = 9)
        assertNotNull(first)
        assertEquals(AudioGuard.Snapshot.STREAM_MUSIC_ID, first!!.streamType)
        assertFalse(first.priorMuted)
        assertEquals(9, first.priorVolume)
        // Repeated engage while active must be a strict no-op
        assertNull(sm.engage(currentMuted = true, currentVolume = 0))

        val json = first.toJsonString()
        val parsed = AudioGuard.Snapshot.fromJsonString(json)
        assertNotNull(parsed)
        assertEquals(first, parsed)

        // Reject non-STREAM_MUSIC snapshots (e.g. STREAM_VOICE_CALL = 0, STREAM_ALARM = 4)
        assertNull(AudioGuard.Snapshot.fromJsonString("""{"active":true,"priorMuted":false,"priorVolume":5,"streamType":0}"""))
        assertNull(AudioGuard.Snapshot.fromJsonString("""{"active":true,"priorMuted":false,"priorVolume":5,"streamType":4}"""))

        val restored = sm.release()
        assertEquals(first, restored)
        assertNull(sm.release())

        // Already-muted phone stays flagged muted so release() never unmutes it
        val mutedSnap = sm.engage(currentMuted = true, currentVolume = 0)
        assertNotNull(mutedSnap)
        assertTrue(mutedSnap!!.priorMuted)
    }

    @Test
    fun temporaryStealthUnlock_honorsMonotonicExpiryRebootAndScreenOff() {
        val timed = AppLockManager.AppRule(
            packageName = "com.example.social",
            appLabel = "Social",
            enabled = true,
            protectionMode = AppLockManager.ProtectionMode.STEALTH_CUSTOM_MESSAGE,
            tempUnlockSetElapsedMs = 10_000L,
            tempUnlockUntilElapsedMs = 310_000L
        )
        assertTrue(AppLockManager.isTemporaryStealthUnlockActive(timed, 100_000L))
        assertFalse(AppLockManager.shouldInterceptAppRule(timed, 100_000L))
        assertFalse(AppLockManager.isTemporaryStealthUnlockActive(timed, 310_001L))
        assertTrue(AppLockManager.shouldInterceptAppRule(timed, 310_001L))
        // Reboot jumps monotonic clock backward -> re-arms stealth shield
        assertFalse(AppLockManager.isTemporaryStealthUnlockActive(timed, 2_000L))

        val tempDir: File = Files.createTempDirectory("ferrite_stealth_test").toFile()
        var nowElapsed = 50_000L
        val mgr = AppLockManager(tempDir, "dev.ferrite", { nowElapsed }, { 1_700_000_000_000L })
        try {
            assertTrue(mgr.setMasterSecretSync("4826", AppLockManager.LockAuthMode.PIN))
            assertTrue(mgr.upsertRule(timed.copy(tempUnlockSetElapsedMs = 0L, tempUnlockUntilElapsedMs = 0L)))
            assertTrue(mgr.grantTemporaryStealthUnlock("com.example.social", durationMs = null, untilScreenOff = true))
            assertNull(mgr.shouldInterceptPackage("com.example.social"))
            mgr.handleDeviceScreenOff()
            assertNotNull(mgr.shouldInterceptPackage("com.example.social"))
        } finally {
            mgr.shutdownExecutorForTests()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun stealthTextSanitizer_andSafeForceStopCommand() {
        assertEquals("Android security issue", AppLockManager.DEFAULT_STEALTH_TITLE)
        assertEquals(
            AppLockManager.DEFAULT_STEALTH_TITLE,
            AppLockManager.sanitizeStealthText("  \u0000\u0007  ", AppLockManager.DEFAULT_STEALTH_TITLE, 120)
        )
        assertEquals(
            "Custom Notice",
            AppLockManager.sanitizeStealthText("Custom\u0000 Notice", AppLockManager.DEFAULT_STEALTH_TITLE, 120)
        )

        val pkgRegex = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$")
        val validator: (String) -> Boolean = { pkgRegex.matches(it) }
        val quoter: (String) -> String = { "'" + it.replace("'", "'\\''") + "'" }

        assertTrue(AppLockManager.isValidForceStopTarget("com.example.game", "dev.ferrite", validator))
        assertFalse(AppLockManager.isValidForceStopTarget("com.android.systemui", "dev.ferrite", validator))
        assertFalse(AppLockManager.isValidForceStopTarget("dev.ferrite", "dev.ferrite", validator))
        assertFalse(AppLockManager.isValidForceStopTarget("com.example.game; rm -rf /", "dev.ferrite", validator))
        assertEquals(
            "am force-stop 'com.example.game'",
            AppLockManager.buildSafeForceStopCommand("com.example.game", "dev.ferrite", validator, quoter)
        )
        assertNull(AppLockManager.buildSafeForceStopCommand("com.example.game && id", "dev.ferrite", validator, quoter))
    }

    @Test
    fun perAppSecrets_areIsolatedFromMaster_andDuressBlocksRuleWrites() {
        val tempDir: File = Files.createTempDirectory("ferrite_perapp_test").toFile()
        val mgr = AppLockManager(tempDir, "dev.ferrite", { 25_000L }, { 1_700_000_000_000L })
        try {
            assertTrue(mgr.setMasterSecretSync("4826", AppLockManager.LockAuthMode.PIN))
            assertTrue(mgr.setDuressSecretSync("1357", AppLockManager.LockAuthMode.PIN))
            val rule = AppLockManager.AppRule(
                packageName = "com.example.bank",
                appLabel = "Bank",
                enabled = true,
                protectionMode = AppLockManager.ProtectionMode.CUSTOM_PIN
            )
            assertTrue(mgr.upsertRule(rule))
            assertTrue(mgr.setAppCustomSecretSync("com.example.bank", "7410", AppLockManager.LockAuthMode.PIN))
            assertTrue(mgr.hasAppCustomSecret("com.example.bank"))

            // Custom secret matches, Master secret does NOT match custom-secret app
            assertEquals(AppLockManager.VerifyStatus.MATCH_MASTER, mgr.verifyAppSecretSync("com.example.bank", "7410").status)
            assertEquals(AppLockManager.VerifyStatus.MISMATCH, mgr.verifyAppSecretSync("com.example.bank", "4826").status)
            // Master secret still unlocks FERRITE itself
            assertEquals(AppLockManager.VerifyStatus.MATCH_MASTER, mgr.verifyMasterOrDuressSync("4826").status)

            // Duress session strictly blocks rule/secret mutations & hides real protected apps
            val rulesBefore = File(tempDir, AppLockManager.FILE_RULES).readText()
            val secretsBefore = File(tempDir, AppLockManager.FILE_SECRETS).readText()
            mgr.lockNow()
            assertEquals(AppLockManager.VerifyStatus.MATCH_DURESS, mgr.verifyMasterOrDuressSync("1357").status)
            assertTrue(mgr.duressSessionActive)
            assertFalse(mgr.upsertRule(rule.copy(appLabel = "Tampered")))
            assertFalse(mgr.removeRule("com.example.bank"))
            assertFalse(mgr.setAppCustomSecretSync("com.example.bank", "9999", AppLockManager.LockAuthMode.PIN))
            assertEquals(rulesBefore, File(tempDir, AppLockManager.FILE_RULES).readText())
            assertEquals(secretsBefore, File(tempDir, AppLockManager.FILE_SECRETS).readText())
        } finally {
            mgr.shutdownExecutorForTests()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun authYieldLease_respects50sMonotonicWindowAndRebootReset() {
        val start = 100_000L
        val until = start + DeviceAppLockOverlay.AUTH_YIELD_LEASE_MS
        assertTrue(DeviceAppLockOverlay.isAuthYieldActive(start, start, until))
        assertTrue(DeviceAppLockOverlay.isAuthYieldActive(start + 49_999L, start, until))
        assertFalse(DeviceAppLockOverlay.isAuthYieldActive(until, start, until))
        assertFalse(DeviceAppLockOverlay.isAuthYieldActive(until + 5_000L, start, until))
        // Reboot clock reset (nowElapsed < setElapsed) invalidates stale lease immediately
        assertFalse(DeviceAppLockOverlay.isAuthYieldActive(1_000L, start, until))
        // Cleared / unset lease is never active
        assertFalse(DeviceAppLockOverlay.isAuthYieldActive(start, 0L, 0L))
    }

    @Test
    fun ruleCacheInvalidation_andAccessibilityEventFilter() {
        val tempDir: File = Files.createTempDirectory("ferrite_cache_test").toFile()
        val mgr = AppLockManager(tempDir, "dev.ferrite", { 5_000L }, { 1_700_000_000_000L })
        try {
            val v0 = mgr.getPolicyVersion()
            assertTrue(mgr.setMasterSecretSync("4826", AppLockManager.LockAuthMode.PIN))
            val v1 = mgr.getPolicyVersion()
            assertTrue("policyVersion must increment after setting master secret", v1 > v0)

            val rule = AppLockManager.AppRule(
                packageName = "com.example.chat",
                appLabel = "Chat",
                enabled = true,
                protectionMode = AppLockManager.ProtectionMode.MASTER_LOCK
            )
            assertTrue(mgr.upsertRule(rule))
            val v2 = mgr.getPolicyVersion()
            assertTrue("policyVersion must increment on upsertRule", v2 > v1)
            assertNotNull(mgr.getCachedSnapshot().rules["com.example.chat"])

            assertTrue(mgr.removeRule("com.example.chat"))
            val v3 = mgr.getPolicyVersion()
            assertTrue("policyVersion must increment on removeRule", v3 > v2)
            assertNull(mgr.getCachedSnapshot().rules["com.example.chat"])

            // Event-type filter: TYPE_WINDOW_STATE_CHANGED is never skipped; SCROLL/TEXT/non-Settings CONTENT are skipped
            assertEquals(
                AppLockManager.LockEventAction.EVALUATE_LOCK_AND_TAMPER,
                AppLockManager.classifyAccessibilityEventForLock(
                    isWindowStateChanged = true,
                    isContentChanged = false,
                    isHighFreqScrollOrText = false,
                    isSettingsPackage = false
                )
            )
            assertEquals(
                AppLockManager.LockEventAction.SKIP,
                AppLockManager.classifyAccessibilityEventForLock(
                    isWindowStateChanged = false,
                    isContentChanged = true,
                    isHighFreqScrollOrText = false,
                    isSettingsPackage = false
                )
            )
            assertEquals(
                AppLockManager.LockEventAction.ANTI_TAMPER_SCAN_ONLY,
                AppLockManager.classifyAccessibilityEventForLock(
                    isWindowStateChanged = false,
                    isContentChanged = true,
                    isHighFreqScrollOrText = false,
                    isSettingsPackage = true
                )
            )
            assertEquals(
                AppLockManager.LockEventAction.SKIP,
                AppLockManager.classifyAccessibilityEventForLock(
                    isWindowStateChanged = false,
                    isContentChanged = false,
                    isHighFreqScrollOrText = true,
                    isSettingsPackage = true
                )
            )
        } finally {
            mgr.shutdownExecutorForTests()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun writeAtomicPrivateFileWithMode_applies0600BeforeWriteAndCleansTmpOnFailure() {
        val tempDir: File = Files.createTempDirectory("ferrite_atomic_0600_test").toFile()
        try {
            val target = File(tempDir, "secrets.json")
            val events = mutableListOf<String>()
            val ok = AppLockManager.writeAtomicPrivateFileWithMode(
                target = target,
                content = "{\"ok\":true}",
                chmodFn = { f ->
                    val phase = if (f.name.endsWith(".tmp")) {
                        if (f.length() == 0L) "chmod_tmp_before_write" else "chmod_tmp_after_write"
                    } else {
                        "chmod_target_after_rename"
                    }
                    events.add(phase)
                }
            )
            assertTrue(ok)
            assertEquals("{\"ok\":true}", target.readText())
            assertFalse(File(tempDir, "secrets.json.tmp").exists())
            assertEquals(listOf("chmod_tmp_before_write", "chmod_target_after_rename"), events)

            // Failure before rename must clean up .tmp and preserve previous target content
            val failed = AppLockManager.writeAtomicPrivateFileWithMode(
                target = target,
                content = "{\"corrupt\":true}",
                chmodFn = {},
                failBeforeRenameForTest = true
            )
            assertFalse(failed)
            assertFalse(File(tempDir, "secrets.json.tmp").exists())
            assertEquals("{\"ok\":true}", target.readText())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun accessibilityModeArbiter_enforcesStrictPrecedenceAndCleanerScope() {
        assertEquals(
            FloatingAccessibilityService.AccessibilityMode.APP_LOCK_SHIELD,
            FloatingAccessibilityService.resolveArbiterMode(
                shieldActive = true,
                cacheCleanerActive = true,
                aiAgentActive = true
            )
        )
        assertEquals(
            FloatingAccessibilityService.AccessibilityMode.CACHE_CLEANER,
            FloatingAccessibilityService.resolveArbiterMode(
                shieldActive = false,
                cacheCleanerActive = true,
                aiAgentActive = true
            )
        )
        assertEquals(
            FloatingAccessibilityService.AccessibilityMode.AI_AGENT,
            FloatingAccessibilityService.resolveArbiterMode(
                shieldActive = false,
                cacheCleanerActive = false,
                aiAgentActive = true
            )
        )
        assertEquals(
            FloatingAccessibilityService.AccessibilityMode.IDLE,
            FloatingAccessibilityService.resolveArbiterMode(
                shieldActive = false,
                cacheCleanerActive = false,
                aiAgentActive = false
            )
        )

        // AI Agent cannot interact under shield, cache cleaner, duress, or on locked/stealth apps
        val blocked = setOf("com.secret.vault")
        assertFalse(
            FloatingAccessibilityService.canAiAgentInteract(
                FloatingAccessibilityService.AccessibilityMode.APP_LOCK_SHIELD,
                "com.example.notes",
                blocked,
                duressActive = false
            )
        )
        assertFalse(
            FloatingAccessibilityService.canAiAgentInteract(
                FloatingAccessibilityService.AccessibilityMode.AI_AGENT,
                "com.secret.vault",
                blocked,
                duressActive = false
            )
        )
        assertFalse(
            FloatingAccessibilityService.canAiAgentInteract(
                FloatingAccessibilityService.AccessibilityMode.AI_AGENT,
                "com.example.notes",
                blocked,
                duressActive = true
            )
        )
        assertTrue(
            FloatingAccessibilityService.canAiAgentInteract(
                FloatingAccessibilityService.AccessibilityMode.AI_AGENT,
                "com.example.notes",
                blocked,
                duressActive = false
            )
        )

        // Cache Cleaner suppresses Anti-Tamper only for non-self target package in Settings
        assertTrue(
            FloatingAccessibilityService.shouldSuppressAntiTamperForCleaner(
                cacheCleanerActive = true,
                activeTargetPkg = "com.example.browser",
                ownPkg = "dev.ferrite",
                eventPkg = "com.android.settings"
            )
        )
        assertFalse(
            FloatingAccessibilityService.shouldSuppressAntiTamperForCleaner(
                cacheCleanerActive = true,
                activeTargetPkg = "dev.ferrite",
                ownPkg = "dev.ferrite",
                eventPkg = "com.android.settings"
            )
        )
        assertFalse(
            FloatingAccessibilityService.shouldSuppressAntiTamperForCleaner(
                cacheCleanerActive = false,
                activeTargetPkg = "com.example.browser",
                ownPkg = "dev.ferrite",
                eventPkg = "com.android.settings"
            )
        )
    }

    @Test
    fun audioGuardSnapshot_tracksDidMuteStreamWhenFocusOrMuteDenied() {
        val sm = AudioGuard.StateMachine()
        val initial = sm.engage(currentMuted = false, currentVolume = 9)
        assertNotNull(initial)
        assertFalse("didMuteStream must start false until OS accepts mute", initial!!.didMuteStream)

        // Denied audio focus / SecurityException: didMuteStream remains false so release won't clobber volume
        val deniedJson = initial.toJsonString()
        val recoveredDenied = AudioGuard.Snapshot.fromJsonString(deniedJson)
        assertNotNull(recoveredDenied)
        assertFalse(recoveredDenied!!.didMuteStream)

        // OS accepted mute: didMuteStream persists as true
        val muted = sm.markDidMuteStream(true)
        assertNotNull(muted)
        assertTrue(muted!!.didMuteStream)
        val recoveredMuted = AudioGuard.Snapshot.fromJsonString(muted.toJsonString())
        assertNotNull(recoveredMuted)
        assertTrue(recoveredMuted!!.didMuteStream)
        assertEquals(9, recoveredMuted.priorVolume)
        assertFalse(recoveredMuted.priorMuted)

        val released = sm.release()
        assertTrue(released!!.didMuteStream)
        assertNull(sm.release())
    }

    @Test
    fun secretBoundaryGuard_coversAllThreeDirsAndPreWrite0600Order() {
        // Exclusions across all 3 secret dirs + traversal safety
        assertTrue(SecretBoundaryGuard.isExcludedPath("/data/user/0/pkg/no_backup/adb_identity/adb_rsa_priv"))
        assertTrue(SecretBoundaryGuard.isExcludedPath("/data/user/0/pkg/no_backup/broker_registry/termux_bridge_token"))
        assertTrue(SecretBoundaryGuard.isExcludedPath("/data/user/0/pkg/no_backup/app_lock/secrets.json"))
        assertTrue(SecretBoundaryGuard.isExcludedPath("app_lock/../other/secrets.json"))
        assertFalse(SecretBoundaryGuard.isExcludedPath("/data/user/0/pkg/files/zarchive_workspace/notes.txt"))

        assertTrue(SecretBoundaryGuard.isSensitiveKey("termux_bridge_token"))
        assertTrue(SecretBoundaryGuard.isSensitiveKey("duress_secret_hash"))
        assertTrue(SecretBoundaryGuard.isSensitiveKey("hf_token"))
        assertFalse(SecretBoundaryGuard.isSensitiveKey("dark_theme"))

        // Atomic 0600 pre-write order & .tmp cleanup
        val tempDir: File = Files.createTempDirectory("ferrite_secret_boundary_test").toFile()
        try {
            val target = File(tempDir, "broker_token")
            val log = mutableListOf<String>()
            val ok = SecretBoundaryGuard.writePrivate0600Atomic(
                target = target,
                text = "secret-hex-value",
                chmodFn = { f, mode ->
                    assertEquals(384, mode)
                    val tag = if (f.name.endsWith(".tmp")) {
                        if (f.length() == 0L) "tmp_0600_before_write" else "tmp_0600_after_write"
                    } else {
                        "target_0600_after_rename"
                    }
                    log.add(tag)
                }
            )
            assertTrue(ok)
            assertEquals("secret-hex-value", target.readText())
            assertFalse(File(tempDir, ".broker_token.ferrite.tmp").exists())
            assertEquals(listOf("tmp_0600_before_write", "target_0600_after_rename"), log)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun mainActivityBackPressChain_enforcesDeterministicPriority() {
        // 1. Self-lock always wins over everything else
        assertEquals(
            MainActivity.BackPressStep.CONSUME_SELF_LOCK,
            MainActivity.resolveBackPressStep(
                selfLockVisible = true,
                lockSettingsOpen = true,
                filesUtilitySheetOpen = true,
                activeTabConsumesBack = true,
                currentSlideIndex = 2
            )
        )
        // 2. Lock Settings sheet beats utility sheets & active tab
        assertEquals(
            MainActivity.BackPressStep.DISMISS_LOCK_SETTINGS,
            MainActivity.resolveBackPressStep(false, true, true, true, 2)
        )
        // 3. Files utility sheets (TextLogEditorSheet / StorageSpaceAnalyzer) beat tab back stack
        assertEquals(
            MainActivity.BackPressStep.DISMISS_FILES_UTILITY,
            MainActivity.resolveBackPressStep(false, false, true, true, 2)
        )
        // 4. Active tab handler (Files search/multi-select/up) beats returning Home
        assertEquals(
            MainActivity.BackPressStep.HANDLE_ACTIVE_TAB,
            MainActivity.resolveBackPressStep(false, false, false, true, 2)
        )
        // 5. Non-Home tab returns to Home
        assertEquals(
            MainActivity.BackPressStep.RETURN_HOME,
            MainActivity.resolveBackPressStep(false, false, false, false, 3)
        )
        // 6. Home slide with no sheets exits cleanly
        assertEquals(
            MainActivity.BackPressStep.EXIT_ACTIVITY,
            MainActivity.resolveBackPressStep(false, false, false, false, 0)
        )
    }

    @Test
    fun appLockManager_processDuressFlagClearsSafely() {
        AppLockManager.setProcessDuressSessionForTest(true)
        assertTrue(AppLockManager.isDuressSessionActive())
        AppLockManager.clearDuressSession()
        assertFalse(AppLockManager.isDuressSessionActive())
    }

    @Test
    fun processDeathRecovery_selfLockReArmAndAudioGuardSnapshotRestore() {
        val tempDir: File = Files.createTempDirectory("ferrite_procdeath_test").toFile()
        val nowElapsed = 120_000L
        val mgr1 = AppLockManager(tempDir, "dev.ferrite", { nowElapsed }, { 1_700_000_000_000L })
        var mgr2: AppLockManager? = null
        try {
            assertTrue(mgr1.setMasterSecretSync("4826", AppLockManager.LockAuthMode.PIN))
            assertTrue(mgr1.updatePolicy { it.copy(masterEnabled = true) })
            mgr1.shutdownExecutorForTests()

            // Simulate process death + fresh manager instance reading persisted noBackupFilesDir/app_lock/
            mgr2 = AppLockManager(tempDir, "dev.ferrite", { nowElapsed + 5_000L }, { 1_700_000_005_000L })
            assertTrue(mgr2.isConfigured())
            assertTrue(mgr2.isAppLocked)

            // Simulate AudioGuard crash snapshot persistence + recovery on restart.
            val snap = AudioGuard.Snapshot(
                active = true,
                priorMuted = false,
                priorVolume = 9,
                streamType = 3,
                didMuteStream = true
            )
            val parsed = AudioGuard.Snapshot.fromJsonString(snap.toJsonString())
            assertNotNull(parsed)
            assertTrue(parsed!!.didMuteStream)
            val sm = AudioGuard.StateMachine()
            sm.loadRecovery(parsed)
            val restored = sm.release()
            assertEquals(9, restored?.priorVolume)
            assertTrue(restored?.didMuteStream == true)
        } finally {
            mgr2?.shutdownExecutorForTests()
            tempDir.deleteRecursively()
        }
    }
}
