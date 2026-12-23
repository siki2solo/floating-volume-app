package com.example.floatingvolume

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * Pure JVM unit tests (zero Robolectric) for Ferrite v6.6 Wave 2A:
 * - 64-hex token validation, constant-time auth, and SO_PEERCRED UID rejection
 * - Length-prefixed binary frame encode/decode (0x00..0xFF, empty EOF, exit codes, cap)
 * - Heartbeat JSON round-trip and VERSION_CODE mismatch restart trigger
 * - Post-reboot elapsedRealtime detection
 * - Starter command & child argv safety (dynamic single-quoted sourceDir, no CLI token, no </dev/null)
 */
class DaemonAndTweaksTest {

    @Test
    fun tokenValidationAndConstantTimePeerAuth_enforceBothUidAnd256BitToken() {
        val validToken = "0123456789abcdef".repeat(4)
        val upperToken = validToken.uppercase()
        val flippedByteToken = "1123456789abcdef".repeat(1) + validToken.substring(16)

        assertTrue(FerriteShellDaemon.isValidTokenHex(validToken))
        assertTrue(FerriteShellDaemon.isValidTokenHex(upperToken))
        assertFalse(FerriteShellDaemon.isValidTokenHex(null))
        assertFalse(FerriteShellDaemon.isValidTokenHex(""))
        assertFalse(FerriteShellDaemon.isValidTokenHex(validToken.dropLast(1)))
        assertFalse(FerriteShellDaemon.isValidTokenHex(validToken + "0"))
        assertFalse(FerriteShellDaemon.isValidTokenHex("g" + validToken.substring(1)))

        // Valid UID + token (case-insensitive hex) passes
        assertTrue(FerriteShellDaemon.verifyPeerAuth(10234, 10234, validToken, validToken))
        assertTrue(FerriteShellDaemon.verifyPeerAuth(10234, 10234, validToken, upperToken))

        // 1-bit/1-nibble flipped token fails
        assertFalse(FerriteShellDaemon.verifyPeerAuth(10234, 10234, validToken, flippedByteToken))

        // Wrong SO_PEERCRED UID fails even with valid token
        assertFalse(FerriteShellDaemon.verifyPeerAuth(10235, 10234, validToken, validToken))
        assertFalse(FerriteShellDaemon.verifyPeerAuth(2000, 10234, validToken, validToken))
        assertFalse(FerriteShellDaemon.verifyPeerAuth(10234, -1, validToken, validToken))
    }

    @Test
    fun binaryFraming_roundTripsAllByteValuesEmptyEofExitCodeAndEnforcesCap() {
        val allBytes = ByteArray(256) { it.toByte() }
        val commandPayload = "id; ls -la /data/local/tmp".toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()

        FerriteShellDaemon.writeFrame(out, FerriteShellDaemon.FRAME_CMD_EXEC_RAW, commandPayload)
        FerriteShellDaemon.writeFrame(out, FerriteShellDaemon.FRAME_STDOUT_CHUNK, allBytes)
        FerriteShellDaemon.writeFrame(out, FerriteShellDaemon.FRAME_STDIN_EOF)
        FerriteShellDaemon.writeFrame(out, FerriteShellDaemon.FRAME_EXEC_EXIT, FerriteShellDaemon.encodeExitCode(137))

        val inp = ByteArrayInputStream(out.toByteArray())
        val f1 = FerriteShellDaemon.readFrame(inp)
        assertNotNull(f1)
        assertEquals(FerriteShellDaemon.FRAME_CMD_EXEC_RAW, f1!!.type)
        assertArrayEquals(commandPayload, f1.payload)

        val f2 = FerriteShellDaemon.readFrame(inp)
        assertNotNull(f2)
        assertEquals(FerriteShellDaemon.FRAME_STDOUT_CHUNK, f2!!.type)
        assertArrayEquals(allBytes, f2.payload)

        val f3 = FerriteShellDaemon.readFrame(inp)
        assertNotNull(f3)
        assertEquals(FerriteShellDaemon.FRAME_STDIN_EOF, f3!!.type)
        assertEquals(0, f3.payload.size)

        val f4 = FerriteShellDaemon.readFrame(inp)
        assertNotNull(f4)
        assertEquals(FerriteShellDaemon.FRAME_EXEC_EXIT, f4!!.type)
        assertEquals(137, FerriteShellDaemon.decodeExitCode(f4.payload))

        // Clean stream EOF returns null
        assertNull(FerriteShellDaemon.readFrame(inp))

        // Encoded buffer matches writeFrame output
        val encoded = FerriteShellDaemon.encodeFrame(FerriteShellDaemon.FRAME_CMD_HEARTBEAT, ByteArray(0))
        assertEquals(5, encoded.size)
        assertEquals(FerriteShellDaemon.FRAME_CMD_HEARTBEAT, encoded[0])

        // Oversized payload length is rejected cleanly
        val badHeader = byteArrayOf(
            FerriteShellDaemon.FRAME_STDOUT_CHUNK,
            0x02, 0x00, 0x00, 0x00 // 32 MiB > 16 MiB cap
        )
        val rejected = runCatching {
            FerriteShellDaemon.readFrame(ByteArrayInputStream(badHeader))
        }.exceptionOrNull()
        assertTrue(rejected is IOException)
    }

    @Test
    fun heartbeatJsonAndVersionMismatch_parseValidateAndTriggerRestart() {
        val raw = FerriteShellDaemon.buildHeartbeatJson(
            versionCode = 34,
            daemonPid = 18421,
            uid = 2000,
            startedAtElapsedMs = 456_789L
        )
        val parsed = FerriteShellDaemon.parseHeartbeatJson(raw)
        assertNotNull(parsed)
        assertEquals(34, parsed!!.versionCode)
        assertEquals(18421, parsed.daemonPid)
        assertEquals(2000, parsed.uid)
        assertEquals(456_789L, parsed.startedAtElapsedMs)

        assertNull(FerriteShellDaemon.parseHeartbeatJson("{invalid"))
        assertNull(FerriteShellDaemon.parseHeartbeatJson("""{"versionCode":34,"daemonPid":0,"uid":2000,"startedAtElapsedMs":10}"""))

        assertTrue(FerriteShellDaemon.needsVersionRestart(33, 34))
        assertTrue(FerriteShellDaemon.needsVersionRestart(35, 34))
        assertFalse(FerriteShellDaemon.needsVersionRestart(34, 34))
    }

    @Test
    fun rebootDetection_flagsElapsedRealtimeRegressionOnlyWhenPriorExists() {
        assertTrue(FerriteShellDaemon.isRebootDetected(50_000L, 120_000L))
        assertFalse(FerriteShellDaemon.isRebootDetected(200_000L, 120_000L))
        assertFalse(FerriteShellDaemon.isRebootDetected(120_000L, 120_000L))
        assertFalse(FerriteShellDaemon.isRebootDetected(50_000L, 0L))
    }

    @Test
    fun starterCommandAndChildArgs_avoidCliTokenLeakDevNullAndHardcodedPaths() {
        val trickyApkPath = "/data/app/~~abc==/my app's dir/base.apk"
        val pkgName = "com.example.floatingvolume"
        val secretToken = "deadbeef".repeat(8)
        val cmd = FerriteShellDaemon.buildStarterCommand(trickyApkPath, pkgName, 10234)

        assertTrue(cmd.contains("CLASSPATH='/data/app/~~abc==/my app'\\''s dir/base.apk'"))
        assertTrue(cmd.contains("--launch --socket=ferrite_uid2000_$pkgName --owner-uid=10234"))
        assertFalse(cmd.contains(secretToken))
        assertFalse(cmd.contains("</dev/null"))
        assertFalse(cmd.contains("/data/local/tmp"))
        assertFalse(cmd.contains("export "))

        val setsidArgs = FerriteShellDaemon.buildChildLaunchArgs(pkgName, "ferrite_uid2000_$pkgName", 10234, "/system/bin/setsid")
        assertEquals("/system/bin/setsid", setsidArgs[0])
        assertEquals("/system/bin/app_process", setsidArgs[1])
        assertTrue(setsidArgs.contains("--daemon"))
        assertTrue(setsidArgs.contains("--socket=ferrite_uid2000_$pkgName"))
        assertTrue(setsidArgs.contains("--owner-uid=10234"))

        val fallbackArgs = FerriteShellDaemon.buildChildLaunchArgs(pkgName, "ferrite_uid2000_$pkgName", 10234, null)
        assertEquals("/system/bin/sh", fallbackArgs[0])
        assertEquals("-c", fallbackArgs[1])
        assertTrue(fallbackArgs[2].contains("trap \"\" HUP; exec /system/bin/app_process"))
        assertFalse(fallbackArgs.joinToString(" ").contains(secretToken))
    }

    @Test
    fun daemonAuth_rejectsUid2000WhenOwnerUidIsAppUidAndAcceptsOwnerUidOnly() {
        val token = "0123456789abcdef".repeat(4)
        val appUid = 10342
        assertFalse(FerriteShellDaemon.verifyPeerAuth(peerUid = 2000, expectedOwnerUid = appUid, token, token))
        assertTrue(FerriteShellDaemon.verifyPeerAuth(peerUid = appUid, expectedOwnerUid = appUid, token, token))
        assertFalse(FerriteShellDaemon.verifyPeerAuth(peerUid = appUid, expectedOwnerUid = appUid, token, "ff".repeat(32)))
    }

    @Test
    fun starterOutputAndFailureFormatting_acceptsOkLaunchedAndPreservesReason() {
        assertTrue(FerriteShellDaemon.isStarterSuccessOutput("OK LAUNCHED"))
        assertTrue(FerriteShellDaemon.isStarterSuccessOutput("OK LAUNCHED\n"))
        assertTrue(FerriteShellDaemon.isStarterSuccessOutput("OK 12345"))
        assertFalse(FerriteShellDaemon.isStarterSuccessOutput("ERR missing CLASSPATH"))
        assertFalse(FerriteShellDaemon.isStarterSuccessOutput(""))
        assertTrue(FerriteShellDaemon.READY_POLL_TIMEOUT_MS >= 8_000L)

        assertEquals(
            "ADB connection closed by remote daemon (EOF).",
            FerriteShellDaemon.formatStarterLaunchFailure(-1, "OK LAUNCHED", "", "ADB connection closed by remote daemon (EOF).")
        )
        assertEquals(
            "ERR daemon child exited immediately (code 3)",
            FerriteShellDaemon.formatStarterLaunchFailure(1, "ERR daemon child exited immediately (code 3)", "", null)
        )
        assertEquals(
            "ClassNotFoundException",
            FerriteShellDaemon.formatStarterLaunchFailure(1, "", "ClassNotFoundException", null)
        )
        assertEquals(
            "Daemon launch failed (exit 2)",
            FerriteShellDaemon.formatStarterLaunchFailure(2, "", "", null)
        )
    }

    @Test
    fun cacheCleanerNodeMatching_honorsHardDenylistDisabledSkipAndSafeConfirm() {
        // Positive OEM storage row matching (AOSP / MIUI / HyperOS / OneUI)
        assertTrue(CacheCleanerController.isStorageEntryNode("Storage & cache", null, null))
        assertTrue(CacheCleanerController.isStorageEntryNode("Storage usage", null, null))
        assertTrue(CacheCleanerController.isStorageEntryNode("Storage", null, null))
        assertFalse(CacheCleanerController.isStorageEntryNode("Clear storage", null, null))

        // Positive Clear cache enabled -> click; disabled (0 B) -> fast skip
        assertEquals(
            CacheCleanerController.CacheNodeDecision.MATCH_CLICK,
            CacheCleanerController.classifyClearCacheCandidate("Clear cache", null, null, isEnabled = true)
        )
        assertEquals(
            CacheCleanerController.CacheNodeDecision.MATCH_SKIP_DISABLED,
            CacheCleanerController.classifyClearCacheCandidate("Clear cache", null, null, isEnabled = false)
        )
        assertEquals(
            CacheCleanerController.CacheNodeDecision.MATCH_CLICK,
            CacheCleanerController.classifyClearCacheCandidate(null, "Clean cache", null, isEnabled = true)
        )

        // Hard denylist rejects across text, contentDescription, AND viewIdResourceName
        val deniedLabels = listOf(
            "Clear data", "Clear all data", "Clear storage", "Manage space",
            "Delete data", "Uninstall", "Force stop", "Wipe"
        )
        for (label in deniedLabels) {
            assertTrue("Should deny text: $label", CacheCleanerController.isDeniedNode(label, null, null))
            assertTrue("Should deny desc: $label", CacheCleanerController.isDeniedNode(null, label, null))
            assertEquals(
                CacheCleanerController.CacheNodeDecision.DENIED,
                CacheCleanerController.classifyClearCacheCandidate(label, null, null, isEnabled = true)
            )
        }
        assertEquals(
            CacheCleanerController.CacheNodeDecision.DENIED,
            CacheCleanerController.classifyClearCacheCandidate(
                "Clear cache", null, "com.android.settings:id/clear_data_button", isEnabled = true
            )
        )

        // Confirmation dialog safe ONLY if it mentions cache and NOT data/storage
        assertTrue(CacheCleanerController.isCacheConfirmDialogSafe("Clear cache for this app?"))
        assertFalse(CacheCleanerController.isCacheConfirmDialogSafe("Clear app data and cache?"))
        assertFalse(CacheCleanerController.isCacheConfirmDialogSafe("Delete all storage?"))
        assertTrue(CacheCleanerController.isSafeConfirmButton("OK", null, null, "Clear cache for this app?"))
        assertFalse(CacheCleanerController.isSafeConfirmButton("OK", null, null, "Clear all data?"))

        // 6-8s per-app timeout enforcement
        assertFalse(CacheCleanerController.isPerAppTimeoutReached(1000L, 7999L, 7000L))
        assertTrue(CacheCleanerController.isPerAppTimeoutReached(1000L, 8000L, 7000L))
        // Clamped lower/upper bounds
        assertTrue(CacheCleanerController.isPerAppTimeoutReached(0L, 6000L, 1000L))
        assertFalse(CacheCleanerController.isPerAppTimeoutReached(0L, 7999L, 20000L))
    }

    @Test
    fun cacheCleanerExternalPathValidator_acceptsOnlyScopedAppCacheAndRejectsFilesOrTraversal() {
        assertTrue(CacheCleanerController.isSafeExternalCacheDirPath("/storage/emulated/0/Android/data/com.example.app/cache"))
        assertTrue(CacheCleanerController.isSafeExternalCacheDirPath("/sdcard/Android/data/com.example.app/cache/", "com.example.app"))
        assertTrue(CacheCleanerController.isSafeExternalCacheChildPath("/storage/emulated/0/Android/data/com.example.app/cache/thumb.bin", "com.example.app"))

        assertFalse(CacheCleanerController.isSafeExternalCacheDirPath("/storage/emulated/0/Android/data/com.example.app/files"))
        assertFalse(CacheCleanerController.isSafeExternalCacheDirPath("/storage/emulated/0/Android/data"))
        assertFalse(CacheCleanerController.isSafeExternalCacheDirPath("/storage/emulated/0/Android/data/../Downloads/cache"))
        assertFalse(CacheCleanerController.isSafeExternalCacheDirPath("/storage/emulated/0/Android/data/com.other.app/cache", "com.example.app"))
        assertFalse(CacheCleanerController.isSafeExternalCacheDirPath("/storage/emulated/0/Android/data/com.example.app/cache/sub"))

        val excluded = CacheCleanerController.normalizeExclusionSet(
            listOf("com.example.keep", "bad..pkg", " "),
            "com.example.floatingvolume"
        )
        assertTrue("com.example.floatingvolume" in excluded)
        assertTrue("com.example.keep" in excluded)
        assertEquals(2, excluded.size)
    }

    @Test
    fun powerTweaksValidators_enforceAllowlistDpiClampDensityParseAndPmPath() {
        // Animation scale allowlist strictly {"0", "0.5", "1"}
        assertTrue(SystemToolsController.isAllowedAnimationScale("0"))
        assertTrue(SystemToolsController.isAllowedAnimationScale("0.5"))
        assertTrue(SystemToolsController.isAllowedAnimationScale("1"))
        assertFalse(SystemToolsController.isAllowedAnimationScale("2"))
        assertFalse(SystemToolsController.isAllowedAnimationScale("0.5; rm -rf /"))
        assertEquals(3, SystemToolsController.buildAnimationScaleCommands("0.5")!!.size)
        assertNull(SystemToolsController.buildAnimationScaleCommands("99"))

        // Phantom Process Killer commands
        val disableCmds = SystemToolsController.buildPhantomProcessCommands(disableKiller = true)
        assertEquals(3, disableCmds.size)
        assertTrue(disableCmds.any { it.contains("max_phantom_processes 2147483647") })
        val restoreCmds = SystemToolsController.buildPhantomProcessCommands(disableKiller = false)
        assertEquals(3, restoreCmds.size)
        assertTrue(restoreCmds.any { it.contains("delete activity_manager max_phantom_processes") })

        // DPI range clamp strictly 120..960
        assertEquals(120, SystemToolsController.clampDpi(40))
        assertEquals(411, SystemToolsController.clampDpi(411))
        assertEquals(960, SystemToolsController.clampDpi(2400))

        // wm density physical + override parser & revert builder
        val overridden = SystemToolsController.parseWmDensityOutput("Physical density: 420\nOverride density: 380\n")
        assertNotNull(overridden)
        assertEquals(420, overridden!!.physicalDensity)
        assertEquals(380, overridden.overrideDensity)
        assertEquals("wm density 380", SystemToolsController.buildDpiRevertCommand(overridden.overrideDensity))

        val physicalOnly = SystemToolsController.parseWmDensityOutput("Physical density: 440\n")
        assertNotNull(physicalOnly)
        assertEquals(440, physicalOnly!!.physicalDensity)
        assertNull(physicalOnly.overrideDensity)
        assertEquals("wm density reset", SystemToolsController.buildDpiRevertCommand(null))
        assertNull(SystemToolsController.parseWmDensityOutput("unknown output"))

        // pm path multi-split APK parser
        val pmOut = """
            package:/data/app/~~abc==/com.example.demo-xyz==/base.apk
            package:/data/app/~~abc==/com.example.demo-xyz==/split_config.arm64_v8a.apk
            package:/data/app/~~abc==/com.example.demo-xyz==/split_config.en.apk
            package:/data/app/../bad/evil.apk
            package:relative/path.apk
            package:/data/app/not_an_apk.txt
        """.trimIndent()
        val parsedPaths = SystemToolsController.parsePmPathOutput(pmOut)
        assertEquals(3, parsedPaths.size)
        assertEquals("/data/app/~~abc==/com.example.demo-xyz==/base.apk", parsedPaths[0])
        assertEquals("/data/app/~~abc==/com.example.demo-xyz==/split_config.arm64_v8a.apk", parsedPaths[1])
        assertEquals("/data/app/~~abc==/com.example.demo-xyz==/split_config.en.apk", parsedPaths[2])
    }

    @Test
    fun ferriteShellDaemon_controlFastPathAndBoundedWorkers() {
        assertEquals(4, FerriteShellDaemon.MAX_WORKER_CONCURRENCY)
        assertTrue(FerriteShellDaemon.SESSION_READ_TIMEOUT_MS >= 60_000)
        assertTrue(FerriteShellDaemon.isControlFastPathFrame(FerriteShellDaemon.FRAME_CMD_HEARTBEAT))
        assertTrue(FerriteShellDaemon.isControlFastPathFrame(FerriteShellDaemon.FRAME_CMD_SHUTDOWN))
        assertFalse(FerriteShellDaemon.isControlFastPathFrame(FerriteShellDaemon.FRAME_CMD_EXEC_RAW))

        assertEquals(4, FerriteExecutors.IO_MAX_THREADS)
        assertEquals(4, FerriteExecutors.ADB_MAX_THREADS)
        assertEquals(2, FerriteExecutors.CRYPTO_MAX_THREADS)
    }

    @Test
    fun processDeathRecovery_daemonSessionRebootDetection() {
        val hb = FerriteShellDaemon.parseHeartbeatJson(
            """{"versionCode":36,"daemonPid":1234,"uid":2000,"startedAtElapsedMs":50000}"""
        )
        assertNotNull(hb)
        assertEquals(36, hb!!.versionCode)
        assertEquals(2000, hb.uid)
        assertFalse(FerriteShellDaemon.isRebootDetected(currentElapsedMs = 80_000L, lastRecordedElapsedMs = 50_000L))
        assertTrue(FerriteShellDaemon.isRebootDetected(currentElapsedMs = 10_000L, lastRecordedElapsedMs = 50_000L))
    }
}
