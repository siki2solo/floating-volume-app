package com.example.floatingvolume

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.system.Os
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Collections
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Isolated, backup-excluded App Lock core stored strictly inside noBackupFilesDir/app_lock/ (0600).
 * Pure JVM helper methods live in the companion object for zero-Robolectric unit tests.
 */
class AppLockManager(
    private val storageDir: File,
    private val ownPackage: String = "",
    private val elapsedClock: () -> Long = { SystemClock.elapsedRealtime() },
    private val wallClock: () -> Long = { System.currentTimeMillis() },
    private val chmodFn: (File) -> Unit = { defaultApplyPosix0600(it) }
) {

    enum class LockAuthMode {
        PIN,
        PASSWORD,
        PATTERN;

        companion object {
            fun fromString(raw: String?): LockAuthMode =
                values().firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: PIN
        }
    }

    enum class SecureWindowMode {
        WHILE_LOCKED,
        ALWAYS,
        OFF;

        companion object {
            fun fromString(raw: String?): SecureWindowMode =
                values().firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: WHILE_LOCKED
        }
    }

    enum class LockOutcome {
        UNLOCKED,
        BIOMETRIC_OK,
        FAILED,
        LOCKOUT,
        DURESS_ACTIVATED,
        LOCKED_NOW,
        SETTINGS_OPENED,
        RESET_LOCK;

        companion object {
            fun fromString(raw: String?): LockOutcome =
                values().firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: FAILED
        }
    }

    enum class VerifyStatus {
        MATCH_MASTER,
        MATCH_DURESS,
        MISMATCH,
        LOCKED_OUT,
        NOT_CONFIGURED,
        BUSY
    }

    data class SecretRecord(
        val saltBase64: String,
        val hashBase64: String,
        val iterations: Int,
        val mode: LockAuthMode
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("saltBase64", saltBase64)
            put("hashBase64", hashBase64)
            put("iterations", iterations)
            put("mode", mode.name)
        }

        companion object {
            fun fromJson(obj: JSONObject?): SecretRecord? {
                obj ?: return null
                val salt = obj.optString("saltBase64", "")
                val hash = obj.optString("hashBase64", "")
                val iters = obj.optInt("iterations", PBKDF2_ITERATIONS)
                if (salt.isBlank() || hash.isBlank() || iters < 1_000) return null
                return SecretRecord(
                    saltBase64 = salt,
                    hashBase64 = hash,
                    iterations = iters,
                    mode = LockAuthMode.fromString(obj.optString("mode", LockAuthMode.PIN.name))
                )
            }
        }
    }

    enum class ProtectionMode {
        MASTER_LOCK,
        CUSTOM_PIN,
        CUSTOM_PASSWORD,
        CUSTOM_PATTERN,
        BIOMETRIC_ONLY,
        STEALTH_FAKE_CRASH,
        STEALTH_CUSTOM_MESSAGE;

        companion object {
            fun fromString(raw: String?): ProtectionMode =
                values().firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: MASTER_LOCK
        }
    }

    data class AppRule(
        val packageName: String,
        val appLabel: String,
        val enabled: Boolean = true,
        val protectionMode: ProtectionMode = ProtectionMode.MASTER_LOCK,
        val customTitle: String = DEFAULT_STEALTH_TITLE,
        val customMessage: String = DEFAULT_STEALTH_MESSAGE,
        val customButtonLabel: String = "Close app",
        val relockTimeoutMs: Long = 0L,
        val lastUnlockedSetElapsedMs: Long = 0L,
        val lastUnlockedAtElapsedMs: Long = 0L,
        val tempUnlockSetElapsedMs: Long = 0L,
        val tempUnlockUntilElapsedMs: Long = 0L,
        val tempUnlockUntilScreenOff: Boolean = false,
        val forceStopOnStealthClose: Boolean = false
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("packageName", packageName)
            put("appLabel", appLabel)
            put("enabled", enabled)
            put("protectionMode", protectionMode.name)
            put("customTitle", customTitle)
            put("customMessage", customMessage)
            put("customButtonLabel", customButtonLabel)
            put("relockTimeoutMs", relockTimeoutMs.coerceAtLeast(0L))
            put("tempUnlockSetElapsedMs", tempUnlockSetElapsedMs.coerceAtLeast(0L))
            put("tempUnlockUntilElapsedMs", tempUnlockUntilElapsedMs.coerceAtLeast(0L))
            put("tempUnlockUntilScreenOff", tempUnlockUntilScreenOff)
            put("forceStopOnStealthClose", forceStopOnStealthClose)
        }

        companion object {
            fun fromJson(obj: JSONObject?): AppRule? {
                obj ?: return null
                val pkg = obj.optString("packageName", "").trim()
                if (pkg.isBlank()) return null
                return AppRule(
                    packageName = pkg,
                    appLabel = obj.optString("appLabel", pkg).ifBlank { pkg },
                    enabled = obj.optBoolean("enabled", true),
                    protectionMode = ProtectionMode.fromString(obj.optString("protectionMode")),
                    customTitle = obj.optString("customTitle", DEFAULT_STEALTH_TITLE),
                    customMessage = obj.optString("customMessage", DEFAULT_STEALTH_MESSAGE),
                    customButtonLabel = obj.optString("customButtonLabel", "Close app"),
                    relockTimeoutMs = obj.optLong("relockTimeoutMs", 0L).coerceAtLeast(0L),
                    tempUnlockSetElapsedMs = obj.optLong("tempUnlockSetElapsedMs", 0L).coerceAtLeast(0L),
                    tempUnlockUntilElapsedMs = obj.optLong("tempUnlockUntilElapsedMs", 0L).coerceAtLeast(0L),
                    tempUnlockUntilScreenOff = obj.optBoolean("tempUnlockUntilScreenOff", false),
                    forceStopOnStealthClose = obj.optBoolean("forceStopOnStealthClose", false)
                )
            }
        }
    }

    data class AppLockConfig(
        val masterEnabled: Boolean = false,
        val biometricEnabled: Boolean = false,
        val scrambleKeypad: Boolean = false,
        val invisiblePattern: Boolean = false,
        val secureWindowMode: SecureWindowMode = SecureWindowMode.WHILE_LOCKED,
        val autoLockTimeoutMs: Long = 0L,
        val lockOnScreenOff: Boolean = true,
        val fakeCrashEnabled: Boolean = false,
        val duressEnabled: Boolean = false,
        val antiTamperEnabled: Boolean = false,
        val failedCount: Int = 0,
        val lockoutSetElapsedMs: Long = 0L,
        val lockoutUntilElapsedMs: Long = 0L,
        val lockedModules: Set<String> = emptySet(),
        val trustedBtRelaxationEnabled: Boolean = false
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("masterEnabled", masterEnabled)
            put("biometricEnabled", biometricEnabled)
            put("scrambleKeypad", scrambleKeypad)
            put("invisiblePattern", invisiblePattern)
            put("secureWindowMode", secureWindowMode.name)
            put("autoLockTimeoutMs", autoLockTimeoutMs.coerceAtLeast(0L))
            put("lockOnScreenOff", lockOnScreenOff)
            put("fakeCrashEnabled", fakeCrashEnabled)
            put("duressEnabled", duressEnabled)
            put("antiTamperEnabled", antiTamperEnabled)
            put("failedCount", failedCount.coerceAtLeast(0))
            put("lockoutSetElapsedMs", lockoutSetElapsedMs.coerceAtLeast(0L))
            put("lockoutUntilElapsedMs", lockoutUntilElapsedMs.coerceAtLeast(0L))
            put("lockedModules", JSONArray(lockedModules.toList()))
            put("trustedBtRelaxationEnabled", trustedBtRelaxationEnabled)
        }

        companion object {
            fun fromJson(obj: JSONObject?): AppLockConfig {
                obj ?: return AppLockConfig()
                val modArr = obj.optJSONArray("lockedModules")
                val mods = LinkedHashSet<String>()
                if (modArr != null) {
                    for (i in 0 until modArr.length()) {
                        val m = modArr.optString(i, "").trim()
                        if (m.isNotEmpty()) mods.add(m)
                    }
                }
                return AppLockConfig(
                    masterEnabled = obj.optBoolean("masterEnabled", false),
                    biometricEnabled = obj.optBoolean("biometricEnabled", false),
                    scrambleKeypad = obj.optBoolean("scrambleKeypad", false),
                    invisiblePattern = obj.optBoolean("invisiblePattern", false),
                    secureWindowMode = SecureWindowMode.fromString(obj.optString("secureWindowMode")),
                    autoLockTimeoutMs = obj.optLong("autoLockTimeoutMs", 0L).coerceAtLeast(0L),
                    lockOnScreenOff = obj.optBoolean("lockOnScreenOff", true),
                    fakeCrashEnabled = obj.optBoolean("fakeCrashEnabled", false),
                    duressEnabled = obj.optBoolean("duressEnabled", false),
                    antiTamperEnabled = obj.optBoolean("antiTamperEnabled", false),
                    failedCount = obj.optInt("failedCount", 0).coerceAtLeast(0),
                    lockoutSetElapsedMs = obj.optLong("lockoutSetElapsedMs", 0L).coerceAtLeast(0L),
                    lockoutUntilElapsedMs = obj.optLong("lockoutUntilElapsedMs", 0L).coerceAtLeast(0L),
                    lockedModules = mods,
                    trustedBtRelaxationEnabled = obj.optBoolean("trustedBtRelaxationEnabled", false)
                )
            }
        }
    }

    data class AttemptLogEntry(
        val timestampMs: Long,
        val scopePkg: String,
        val methodLabel: String,
        val outcome: LockOutcome
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("timestampMs", timestampMs)
            put("scopePkg", scopePkg)
            put("methodLabel", methodLabel)
            put("outcome", outcome.name)
        }

        companion object {
            fun fromJson(obj: JSONObject?): AttemptLogEntry? {
                obj ?: return null
                return AttemptLogEntry(
                    timestampMs = obj.optLong("timestampMs", 0L),
                    scopePkg = obj.optString("scopePkg", "ferrite"),
                    methodLabel = obj.optString("methodLabel", "unknown"),
                    outcome = LockOutcome.fromString(obj.optString("outcome"))
                )
            }
        }
    }

    data class VerifyResult(
        val status: VerifyStatus,
        val remainingLockoutMs: Long = 0L,
        val failedCount: Int = 0
    )

    data class CachedLockSnapshot(
        val version: Long = 0L,
        val configured: Boolean = false,
        val config: AppLockConfig = AppLockConfig(),
        val rules: Map<String, AppRule> = emptyMap()
    )

    private val lock = Any()
    private val configFile = File(storageDir, FILE_CONFIG)
    private val secretsFile = File(storageDir, FILE_SECRETS)
    private val attemptLogFile = File(storageDir, FILE_ATTEMPT_LOG)
    private val rulesFile = File(storageDir, FILE_RULES)
    private val cryptoExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "FerriteAppLockCrypto").apply { isDaemon = true }
    }
    private val verifyInFlight = AtomicBoolean(false)

    private var config: AppLockConfig = AppLockConfig()
    private var masterSecret: SecretRecord? = null
    private var duressSecret: SecretRecord? = null
    private val appSecrets: MutableMap<String, SecretRecord> = mutableMapOf()
    private val appRules: MutableMap<String, AppRule> = mutableMapOf()
    private var attemptLog: MutableList<AttemptLogEntry> = mutableListOf()
    private val unlockedModulesThisSession = Collections.synchronizedSet(HashSet<String>())

    @Volatile
    var isAppLocked: Boolean = false
        private set

    @Volatile
    var duressSessionActive: Boolean = false
        private set

    @Volatile
    private var backgroundedSetElapsedMs: Long = 0L

    @Volatile
    private var backgroundedAtElapsedMs: Long = 0L

    @Volatile
    private var antiTamperGraceSetElapsedMs: Long = 0L

    @Volatile
    private var antiTamperGraceUntilElapsedMs: Long = 0L

    init {
        ensureStorageDir()
        reloadFromDisk()
        clampRebootStaleLockoutLocked()
        if (config.masterEnabled && masterSecret != null) {
            isAppLocked = true
        }
        synchronized(lock) {
            publishSnapshotLocked()
        }
    }

    fun getAudioGuardSnapshotFile(): File = File(storageDir, FILE_AUDIO_GUARD_SNAPSHOT)

    private fun ensureStorageDir() {
        synchronized(lock) {
            if (!storageDir.exists()) {
                runCatching { storageDir.mkdirs() }
            }
            applyPosixMode(storageDir, 448) // 0700
        }
    }

    private fun reloadFromDisk() {
        synchronized(lock) {
            config = readJsonFile(configFile)?.let { AppLockConfig.fromJson(it) } ?: AppLockConfig()
            val secObj = readJsonFile(secretsFile)
            masterSecret = SecretRecord.fromJson(secObj?.optJSONObject("master"))
            duressSecret = SecretRecord.fromJson(secObj?.optJSONObject("duress"))
            appSecrets.clear()
            secObj?.optJSONObject("apps")?.let { appsObj ->
                val keys = appsObj.keys()
                while (keys.hasNext()) {
                    val pkgKey = keys.next()
                    SecretRecord.fromJson(appsObj.optJSONObject(pkgKey))?.let { appSecrets[pkgKey] = it }
                }
            }
            appRules.clear()
            val rulesObj = readJsonFile(rulesFile)
            rulesObj?.keys()?.let { keys ->
                while (keys.hasNext()) {
                    val pkgKey = keys.next()
                    AppRule.fromJson(rulesObj.optJSONObject(pkgKey))?.let { appRules[pkgKey] = it }
                }
            }
            val logArr = readJsonArrayFile(attemptLogFile)
            attemptLog = mutableListOf()
            if (logArr != null) {
                for (i in 0 until logArr.length()) {
                    AttemptLogEntry.fromJson(logArr.optJSONObject(i))?.let { attemptLog.add(it) }
                }
            }
            if (attemptLog.size > MAX_ATTEMPT_LOG) {
                attemptLog = attemptLog.takeLast(MAX_ATTEMPT_LOG).toMutableList()
            }
            publishSnapshotLocked()
        }
    }

    private fun clampRebootStaleLockoutLocked() {
        val now = elapsedClock()
        if (config.lockoutUntilElapsedMs > 0L) {
            val remaining = computeRemainingLockoutMs(
                nowElapsedMs = now,
                lockoutSetElapsedMs = config.lockoutSetElapsedMs,
                lockoutUntilElapsedMs = config.lockoutUntilElapsedMs
            )
            if (remaining <= 0L) {
                config = config.copy(lockoutSetElapsedMs = 0L, lockoutUntilElapsedMs = 0L)
                persistConfigLocked()
            } else {
                val expectedUntil = now + remaining
                if (expectedUntil < config.lockoutUntilElapsedMs) {
                    config = config.copy(
                        lockoutSetElapsedMs = now,
                        lockoutUntilElapsedMs = expectedUntil
                    )
                    persistConfigLocked()
                }
            }
        }
    }

    fun getConfig(): AppLockConfig = synchronized(lock) { config }

    fun getCachedSnapshot(): CachedLockSnapshot = processCachedSnapshot

    fun getPolicyVersion(): Long = processPolicyVersion.get()

    private fun publishSnapshotLocked() {
        val nextVer = processPolicyVersion.incrementAndGet()
        val snap = CachedLockSnapshot(
            version = nextVer,
            configured = config.masterEnabled && masterSecret != null,
            config = config,
            rules = appRules.toMap()
        )
        processCachedSnapshot = snap
    }

    fun isConfigured(): Boolean = synchronized(lock) {
        config.masterEnabled && masterSecret != null
    }

    fun getMasterMode(): LockAuthMode = synchronized(lock) {
        masterSecret?.mode ?: LockAuthMode.PIN
    }

    fun getDuressMode(): LockAuthMode = synchronized(lock) {
        duressSecret?.mode ?: LockAuthMode.PIN
    }

    fun hasDuressSecret(): Boolean = synchronized(lock) {
        config.duressEnabled && duressSecret != null
    }

    fun getAttemptLog(): List<AttemptLogEntry> = synchronized(lock) {
        if (duressSessionActive) emptyList() else attemptLog.toList().asReversed()
    }

    fun getRemainingLockoutMs(): Long = synchronized(lock) {
        val now = elapsedClock()
        val rem = computeRemainingLockoutMs(now, config.lockoutSetElapsedMs, config.lockoutUntilElapsedMs)
        if (rem <= 0L && config.lockoutUntilElapsedMs > 0L) {
            config = config.copy(lockoutSetElapsedMs = 0L, lockoutUntilElapsedMs = 0L)
            persistConfigLocked()
        }
        rem
    }

    fun shouldUseFlagSecure(): Boolean = synchronized(lock) {
        if (duressSessionActive) return false
        when (config.secureWindowMode) {
            SecureWindowMode.ALWAYS -> true
            SecureWindowMode.WHILE_LOCKED -> isConfigured() && isAppLocked
            SecureWindowMode.OFF -> false
        }
    }

    fun lockNow() {
        synchronized(lock) {
            duressSessionActive = false
            processDuressSessionActive = false
            unlockedModulesThisSession.clear()
            if (isConfigured()) {
                isAppLocked = true
                recordLogLocked("ferrite", "Manual", LockOutcome.LOCKED_NOW)
            }
        }
    }

    fun markBackgrounded() {
        val now = elapsedClock()
        backgroundedSetElapsedMs = now
        backgroundedAtElapsedMs = now
    }

    fun handleScreenOff() {
        synchronized(lock) {
            duressSessionActive = false
            processDuressSessionActive = false
            unlockedModulesThisSession.clear()
            if (isConfigured() && config.lockOnScreenOff) {
                isAppLocked = true
            }
        }
    }

    fun isModuleLocked(moduleId: String): Boolean = synchronized(lock) {
        if (!isConfigured()) return false
        if (isAppLocked) return true
        if (moduleId !in config.lockedModules) return false
        !unlockedModulesThisSession.contains(moduleId)
    }

    fun unlockModule(moduleId: String) {
        synchronized(lock) {
            if (!duressSessionActive) {
                unlockedModulesThisSession.add(moduleId)
            }
        }
    }

    fun setModuleLockEnabled(moduleId: String, enabled: Boolean): Boolean {
        return updatePolicy { cur ->
            val next = cur.lockedModules.toMutableSet()
            if (enabled) next.add(moduleId) else next.remove(moduleId)
            cur.copy(lockedModules = next)
        }
    }

    fun unlockViaDeviceCredential(): Boolean {
        synchronized(lock) {
            if (duressSessionActive || !isConfigured()) return false
        }
        completeBiometricUnlock()
        return true
    }

    fun checkAutoRelockOnResume(): Boolean {
        synchronized(lock) {
            if (!isConfigured()) {
                isAppLocked = false
                duressSessionActive = false
                processDuressSessionActive = false
                return false
            }
            if (isAppLocked) return true
            val bgAt = backgroundedAtElapsedMs
            val bgSet = backgroundedSetElapsedMs
            if (bgAt <= 0L) return false
            val now = elapsedClock()
            val shouldLock = if (now < bgSet) {
                // Device rebooted while backgrounded
                true
            } else {
                val awayMs = (now - bgAt).coerceAtLeast(0L)
                val timeout = config.autoLockTimeoutMs
                timeout <= 0L || awayMs >= timeout
            }
            if (shouldLock) {
                duressSessionActive = false
                processDuressSessionActive = false
                isAppLocked = true
            }
            return isAppLocked
        }
    }

    fun completeBiometricUnlock() {
        synchronized(lock) {
            duressSessionActive = false
            processDuressSessionActive = false
            isAppLocked = false
            backgroundedAtElapsedMs = 0L
            config = config.copy(failedCount = 0, lockoutSetElapsedMs = 0L, lockoutUntilElapsedMs = 0L)
            persistConfigLocked()
            recordLogLocked("ferrite", "Biometric/Keyguard", LockOutcome.BIOMETRIC_OK)
        }
    }

    fun recordSettingsOpened() {
        synchronized(lock) {
            if (duressSessionActive) return
            recordLogLocked("ferrite", "Settings", LockOutcome.SETTINGS_OPENED)
        }
    }

    /**
     * Updates non-secret policy settings. Strictly blocked (no-op returning false) in Duress Decoy Mode.
     */
    fun updatePolicy(transform: (AppLockConfig) -> AppLockConfig): Boolean {
        synchronized(lock) {
            if (duressSessionActive) return false
            val next = transform(config).copy(
                failedCount = config.failedCount,
                lockoutSetElapsedMs = config.lockoutSetElapsedMs,
                lockoutUntilElapsedMs = config.lockoutUntilElapsedMs
            )
            config = next
            persistConfigLocked()
            return true
        }
    }

    fun clearAttemptLog(): Boolean {
        synchronized(lock) {
            if (duressSessionActive) return false
            attemptLog.clear()
            persistAttemptLogLocked()
            return true
        }
    }

    fun disableMasterLock(): Boolean {
        synchronized(lock) {
            if (duressSessionActive) return false
            masterSecret = null
            duressSecret = null
            config = AppLockConfig()
            isAppLocked = false
            backgroundedAtElapsedMs = 0L
            persistConfigLocked()
            persistSecretsLocked()
            recordLogLocked("ferrite", "Master", LockOutcome.RESET_LOCK)
            return true
        }
    }

    fun removeDuressSecret(): Boolean {
        synchronized(lock) {
            if (duressSessionActive) return false
            duressSecret = null
            config = config.copy(duressEnabled = false)
            persistConfigLocked()
            persistSecretsLocked()
            return true
        }
    }

    /**
     * Synchronous helper for pure-JVM tests and internal executor work.
     * Returns false without modifying disk when Duress Decoy Mode is active.
     */
    fun setMasterSecretSync(secret: String, mode: LockAuthMode): Boolean {
        if (duressSessionActive) return false
        val normalized = normalizeSecretInput(secret, mode) ?: return false
        val rec = deriveSecretRecord(normalized, mode)
        synchronized(lock) {
            if (duressSessionActive) return false
            masterSecret = rec
            config = config.copy(
                masterEnabled = true,
                failedCount = 0,
                lockoutSetElapsedMs = 0L,
                lockoutUntilElapsedMs = 0L
            )
            isAppLocked = false
            backgroundedAtElapsedMs = 0L
            persistSecretsLocked()
            persistConfigLocked()
            recordLogLocked("ferrite", mode.name, LockOutcome.UNLOCKED)
            return true
        }
    }

    fun setMasterSecretAsync(secret: String, mode: LockAuthMode, onDone: (Boolean) -> Unit) {
        if (duressSessionActive) {
            onDone(false)
            return
        }
        cryptoExecutor.execute {
            val ok = runCatching { setMasterSecretSync(secret, mode) }.getOrDefault(false)
            onDone(ok)
        }
    }

    fun setDuressSecretSync(secret: String, mode: LockAuthMode): Boolean {
        if (duressSessionActive) return false
        val normalized = normalizeSecretInput(secret, mode) ?: return false
        val masterRec = synchronized(lock) { masterSecret } ?: return false
        if (verifySecretRecord(normalized, masterRec)) {
            return false // Duress code must differ from Master code
        }
        val rec = deriveSecretRecord(normalized, mode)
        synchronized(lock) {
            if (duressSessionActive) return false
            duressSecret = rec
            config = config.copy(duressEnabled = true)
            persistSecretsLocked()
            persistConfigLocked()
            return true
        }
    }

    fun setDuressSecretAsync(secret: String, mode: LockAuthMode, onDone: (Boolean) -> Unit) {
        if (duressSessionActive) {
            onDone(false)
            return
        }
        cryptoExecutor.execute {
            val ok = runCatching { setDuressSecretSync(secret, mode) }.getOrDefault(false)
            onDone(ok)
        }
    }

    /**
     * Synchronous verification core used by both background executor and pure-JVM unit tests.
     */
    fun verifyMasterOrDuressSync(candidate: String, unlockAppOnMatch: Boolean = true): VerifyResult {
        val snapshotMaster: SecretRecord
        val snapshotDuress: SecretRecord?
        val snapshotDuressEnabled: Boolean
        synchronized(lock) {
            val now = elapsedClock()
            val rem = computeRemainingLockoutMs(now, config.lockoutSetElapsedMs, config.lockoutUntilElapsedMs)
            if (rem > 0L) {
                return VerifyResult(VerifyStatus.LOCKED_OUT, remainingLockoutMs = rem, failedCount = config.failedCount)
            }
            if (config.lockoutUntilElapsedMs > 0L) {
                config = config.copy(lockoutSetElapsedMs = 0L, lockoutUntilElapsedMs = 0L)
                persistConfigLocked()
            }
            val m = masterSecret
            if (!config.masterEnabled || m == null) {
                return VerifyResult(VerifyStatus.NOT_CONFIGURED)
            }
            snapshotMaster = m
            snapshotDuress = duressSecret
            snapshotDuressEnabled = config.duressEnabled
        }

        val normalized = normalizeSecretInput(candidate, snapshotMaster.mode) ?: ""
        val masterOk = normalized.isNotEmpty() && verifySecretRecord(normalized, snapshotMaster)
        if (masterOk) {
            synchronized(lock) {
                duressSessionActive = false
                processDuressSessionActive = false
                if (unlockAppOnMatch) {
                    isAppLocked = false
                    backgroundedAtElapsedMs = 0L
                }
                config = config.copy(failedCount = 0, lockoutSetElapsedMs = 0L, lockoutUntilElapsedMs = 0L)
                persistConfigLocked()
                recordLogLocked("ferrite", snapshotMaster.mode.name, LockOutcome.UNLOCKED)
                return VerifyResult(VerifyStatus.MATCH_MASTER)
            }
        }

        if (unlockAppOnMatch && snapshotDuressEnabled && snapshotDuress != null) {
            val duressNorm = normalizeSecretInput(candidate, snapshotDuress.mode) ?: ""
            if (duressNorm.isNotEmpty() && verifySecretRecord(duressNorm, snapshotDuress)) {
                synchronized(lock) {
                    duressSessionActive = true
                    processDuressSessionActive = true
                    isAppLocked = false
                    backgroundedAtElapsedMs = 0L
                    // Do NOT mutate persisted failedCount, config, or secrets during duress entry.
                    return VerifyResult(VerifyStatus.MATCH_DURESS)
                }
            }
        }

        synchronized(lock) {
            val nextFails = config.failedCount + 1
            val lockoutDur = computeLockoutDurationMs(nextFails)
            val now = elapsedClock()
            config = if (lockoutDur > 0L) {
                val clampedDur = lockoutDur.coerceAtMost(MAX_LOCKOUT_MS)
                config.copy(
                    failedCount = nextFails,
                    lockoutSetElapsedMs = now,
                    lockoutUntilElapsedMs = now + clampedDur
                )
            } else {
                config.copy(failedCount = nextFails)
            }
            persistConfigLocked()
            val outcome = if (lockoutDur > 0L) LockOutcome.LOCKOUT else LockOutcome.FAILED
            recordLogLocked("ferrite", snapshotMaster.mode.name, outcome)
            val rem = if (lockoutDur > 0L) lockoutDur.coerceAtMost(MAX_LOCKOUT_MS) else 0L
            return VerifyResult(
                status = if (rem > 0L) VerifyStatus.LOCKED_OUT else VerifyStatus.MISMATCH,
                remainingLockoutMs = rem,
                failedCount = nextFails
            )
        }
    }

    /**
     * Off-main-thread 310k-round PBKDF2 verification (PBKDF2_ITERATIONS) with input debounce guard.
     */
    fun verifyMasterOrDuressAsync(
        candidate: String,
        unlockAppOnMatch: Boolean = true,
        onResult: (VerifyResult) -> Unit
    ) {
        if (!verifyInFlight.compareAndSet(false, true)) {
            onResult(VerifyResult(VerifyStatus.BUSY))
            return
        }
        cryptoExecutor.execute {
            try {
                val result = runCatching { verifyMasterOrDuressSync(candidate, unlockAppOnMatch) }
                    .getOrElse { VerifyResult(VerifyStatus.MISMATCH) }
                onResult(result)
            } finally {
                verifyInFlight.set(false)
            }
        }
    }

    fun exitDuressAndLock() {
        synchronized(lock) {
            duressSessionActive = false
            if (isConfigured()) {
                isAppLocked = true
            }
        }
    }

    fun shutdownExecutorForTests() {
        runCatching { cryptoExecutor.shutdownNow() }
    }

    // --- Wave 2: Per-App Rules, Temporary Stealth Unlock, Anti-Tamper Grace ---

    fun getAllRules(): List<AppRule> = synchronized(lock) {
        if (duressSessionActive) emptyList() else appRules.values.sortedBy { it.appLabel.lowercase(Locale.US) }
    }

    fun getRule(packageName: String): AppRule? = synchronized(lock) {
        if (duressSessionActive) null else appRules[packageName]
    }

    fun upsertRule(rule: AppRule, extraBlockedPackages: Set<String> = emptySet()): Boolean {
        synchronized(lock) {
            if (duressSessionActive) return false
            if (isCriticalSystemPackage(rule.packageName, ownPackage, extraBlockedPackages)) return false
            val sanitized = rule.copy(
                appLabel = rule.appLabel.trim().ifBlank { rule.packageName }.take(80),
                customTitle = sanitizeStealthText(rule.customTitle, DEFAULT_STEALTH_TITLE, 120),
                customMessage = sanitizeStealthText(rule.customMessage, DEFAULT_STEALTH_MESSAGE, 260),
                customButtonLabel = sanitizeStealthText(rule.customButtonLabel, "Close app", 32)
            )
            appRules[sanitized.packageName] = sanitized
            persistRulesLocked()
            return true
        }
    }

    fun removeRule(packageName: String): Boolean {
        synchronized(lock) {
            if (duressSessionActive) return false
            val removed = appRules.remove(packageName) != null
            appSecrets.remove(packageName)
            persistRulesLocked()
            persistSecretsLocked()
            return removed
        }
    }

    fun hasAppCustomSecret(packageName: String): Boolean = synchronized(lock) {
        appSecrets.containsKey(packageName)
    }

    fun setAppCustomSecretSync(packageName: String, secret: String, mode: LockAuthMode): Boolean {
        if (duressSessionActive) return false
        val normalized = normalizeSecretInput(secret, mode) ?: return false
        val rec = deriveSecretRecord(normalized, mode)
        synchronized(lock) {
            if (duressSessionActive) return false
            appSecrets[packageName] = rec
            persistSecretsLocked()
            return true
        }
    }

    fun setAppCustomSecretAsync(packageName: String, secret: String, mode: LockAuthMode, onDone: (Boolean) -> Unit) {
        if (duressSessionActive) {
            onDone(false)
            return
        }
        cryptoExecutor.execute {
            val ok = runCatching { setAppCustomSecretSync(packageName, secret, mode) }.getOrDefault(false)
            onDone(ok)
        }
    }

    private val appFailedCounts = mutableMapOf<String, Int>()
    private val appLockoutSetElapsedMs = mutableMapOf<String, Long>()
    private val appLockoutUntilElapsedMs = mutableMapOf<String, Long>()

    fun verifyAppSecretSync(packageName: String, candidate: String): VerifyResult {
        val customRec: SecretRecord?
        synchronized(lock) {
            val now = elapsedClock()
            val rule = appRules[packageName]
            val wantsCustom = rule != null && (
                rule.protectionMode == ProtectionMode.CUSTOM_PIN ||
                    rule.protectionMode == ProtectionMode.CUSTOM_PASSWORD ||
                    rule.protectionMode == ProtectionMode.CUSTOM_PATTERN
                )
            customRec = if (wantsCustom) appSecrets[packageName] else null
            if (customRec != null) {
                val appSet = appLockoutSetElapsedMs[packageName] ?: 0L
                val appUntil = appLockoutUntilElapsedMs[packageName] ?: 0L
                val rem = computeRemainingLockoutMs(now, appSet, appUntil)
                if (rem > 0L) {
                    return VerifyResult(VerifyStatus.LOCKED_OUT, remainingLockoutMs = rem, failedCount = appFailedCounts[packageName] ?: 0)
                }
                if (appUntil > 0L) {
                    appLockoutSetElapsedMs.remove(packageName)
                    appLockoutUntilElapsedMs.remove(packageName)
                }
            }
        }
        if (customRec == null) {
            return verifyMasterOrDuressSync(candidate, unlockAppOnMatch = false)
        }
        val norm = normalizeSecretInput(candidate, customRec.mode) ?: ""
        val ok = norm.isNotEmpty() && verifySecretRecord(norm, customRec)
        if (ok) {
            synchronized(lock) {
                appFailedCounts.remove(packageName)
                appLockoutSetElapsedMs.remove(packageName)
                appLockoutUntilElapsedMs.remove(packageName)
                recordLogLocked(packageName, "CUSTOM_${customRec.mode.name}", LockOutcome.UNLOCKED)
                return VerifyResult(VerifyStatus.MATCH_MASTER)
            }
        }
        synchronized(lock) {
            val nextFails = (appFailedCounts[packageName] ?: 0) + 1
            appFailedCounts[packageName] = nextFails
            val lockoutDur = computeLockoutDurationMs(nextFails).coerceAtMost(MAX_LOCKOUT_MS)
            val now = elapsedClock()
            if (lockoutDur > 0L) {
                appLockoutSetElapsedMs[packageName] = now
                appLockoutUntilElapsedMs[packageName] = now + lockoutDur
            }
            recordLogLocked(packageName, "CUSTOM_${customRec.mode.name}", if (lockoutDur > 0L) LockOutcome.LOCKOUT else LockOutcome.FAILED)
            return VerifyResult(
                status = if (lockoutDur > 0L) VerifyStatus.LOCKED_OUT else VerifyStatus.MISMATCH,
                remainingLockoutMs = lockoutDur,
                failedCount = nextFails
            )
        }
    }

    fun verifyAppSecretAsync(packageName: String, candidate: String, onResult: (VerifyResult) -> Unit) {
        if (!verifyInFlight.compareAndSet(false, true)) {
            onResult(VerifyResult(VerifyStatus.BUSY))
            return
        }
        cryptoExecutor.execute {
            try {
                val res = runCatching { verifyAppSecretSync(packageName, candidate) }
                    .getOrElse { VerifyResult(VerifyStatus.MISMATCH) }
                onResult(res)
            } finally {
                verifyInFlight.set(false)
            }
        }
    }

    fun markAppUnlocked(packageName: String) {
        synchronized(lock) {
            val existing = appRules[packageName] ?: return
            val now = elapsedClock()
            appRules[packageName] = existing.copy(
                lastUnlockedSetElapsedMs = now,
                lastUnlockedAtElapsedMs = now
            )
            publishSnapshotLocked()
        }
    }

    fun grantTemporaryStealthUnlock(packageName: String, durationMs: Long?, untilScreenOff: Boolean): Boolean {
        synchronized(lock) {
            if (duressSessionActive) return false
            val existing = appRules[packageName] ?: return false
            val now = elapsedClock()
            val updated = existing.copy(
                tempUnlockSetElapsedMs = now,
                tempUnlockUntilElapsedMs = if (durationMs != null && durationMs > 0L) now + durationMs else 0L,
                tempUnlockUntilScreenOff = untilScreenOff
            )
            appRules[packageName] = updated
            persistRulesLocked()
            return true
        }
    }

    fun clearTemporaryStealthUnlock(packageName: String): Boolean {
        synchronized(lock) {
            if (duressSessionActive) return false
            val existing = appRules[packageName] ?: return false
            appRules[packageName] = existing.copy(
                tempUnlockSetElapsedMs = 0L,
                tempUnlockUntilElapsedMs = 0L,
                tempUnlockUntilScreenOff = false
            )
            persistRulesLocked()
            return true
        }
    }

    fun handleDeviceScreenOff() {
        synchronized(lock) {
            handleScreenOff()
            clearAntiTamperGrace()
            var rulesDirty = false
            appRules.keys.toList().forEach { pkgKey ->
                val r = appRules[pkgKey] ?: return@forEach
                val clearScreenOffTemp = r.tempUnlockUntilScreenOff
                val clearNormalUnlock = r.lastUnlockedAtElapsedMs > 0L && !isStealthMode(r.protectionMode)
                if (clearScreenOffTemp || clearNormalUnlock) {
                    appRules[pkgKey] = r.copy(
                        lastUnlockedSetElapsedMs = 0L,
                        lastUnlockedAtElapsedMs = 0L,
                        tempUnlockSetElapsedMs = if (clearScreenOffTemp) 0L else r.tempUnlockSetElapsedMs,
                        tempUnlockUntilElapsedMs = if (clearScreenOffTemp) 0L else r.tempUnlockUntilElapsedMs,
                        tempUnlockUntilScreenOff = false
                    )
                    if (clearScreenOffTemp) rulesDirty = true
                }
            }
            if (rulesDirty) persistRulesLocked() else publishSnapshotLocked()
        }
    }

    fun grantAntiTamperGrace(durationMs: Long = ANTI_TAMPER_GRACE_MS) {
        val now = elapsedClock()
        antiTamperGraceSetElapsedMs = now
        antiTamperGraceUntilElapsedMs = now + durationMs.coerceIn(10_000L, 120_000L)
    }

    fun clearAntiTamperGrace() {
        antiTamperGraceSetElapsedMs = 0L
        antiTamperGraceUntilElapsedMs = 0L
    }

    fun shouldShowAntiTamperPrompt(pkgName: String, windowText: String): Boolean {
        val cfg = getConfig()
        if (!isConfigured() || !cfg.antiTamperEnabled) return false
        if (isAntiTamperGraceActive(elapsedClock(), antiTamperGraceSetElapsedMs, antiTamperGraceUntilElapsedMs)) {
            return false
        }
        return isTargetedAntiTamperScreen(pkgName, windowText, ownPackage)
    }

    fun shouldInterceptPackage(packageName: String): AppRule? {
        val snap = processCachedSnapshot
        if (!snap.configured) return null
        val rule = snap.rules[packageName] ?: return null
        return if (shouldInterceptAppRule(rule, elapsedClock())) rule else null
    }

    private fun recordLogLocked(scopePkg: String, methodLabel: String, outcome: LockOutcome) {
        val entry = AttemptLogEntry(
            timestampMs = wallClock(),
            scopePkg = scopePkg.take(80),
            methodLabel = methodLabel.take(40),
            outcome = outcome
        )
        attemptLog = appendRedactedLogEntry(attemptLog, entry, MAX_ATTEMPT_LOG).toMutableList()
        persistAttemptLogLocked()
    }

    private fun persistConfigLocked() {
        writeAtomicPrivateFile(configFile, config.toJson().toString())
        publishSnapshotLocked()
    }

    private fun persistRulesLocked() {
        val root = JSONObject()
        appRules.forEach { (pkgKey, r) -> root.put(pkgKey, r.toJson()) }
        writeAtomicPrivateFile(rulesFile, root.toString())
        publishSnapshotLocked()
    }

    private fun persistSecretsLocked() {
        val root = JSONObject().apply {
            masterSecret?.let { put("master", it.toJson()) }
            duressSecret?.let { put("duress", it.toJson()) }
            if (appSecrets.isNotEmpty()) {
                val appsObj = JSONObject()
                appSecrets.forEach { (pkgKey, rec) -> appsObj.put(pkgKey, rec.toJson()) }
                put("apps", appsObj)
            }
        }
        writeAtomicPrivateFile(secretsFile, root.toString())
        publishSnapshotLocked()
    }

    private fun persistAttemptLogLocked() {
        val arr = JSONArray()
        attemptLog.forEach { arr.put(it.toJson()) }
        writeAtomicPrivateFile(attemptLogFile, arr.toString())
    }

    private fun writeAtomicPrivateFile(target: File, content: String) {
        writeAtomicPrivateFileWithMode(target, content, chmodFn)
    }

    private fun readJsonFile(file: File): JSONObject? = runCatching {
        if (!file.exists() || !file.isFile) return null
        JSONObject(file.readText(StandardCharsets.UTF_8))
    }.getOrNull()

    private fun readJsonArrayFile(file: File): JSONArray? = runCatching {
        if (!file.exists() || !file.isFile) return null
        JSONArray(file.readText(StandardCharsets.UTF_8))
    }.getOrNull()

    private fun applyPosixMode(file: File, modeOctalInt: Int) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                Os.chmod(file.absolutePath, modeOctalInt)
            }
        }
    }

    enum class LockEventAction {
        EVALUATE_LOCK_AND_TAMPER,
        ANTI_TAMPER_SCAN_ONLY,
        SKIP
    }

    companion object {
        fun classifyAccessibilityEventForLock(
            isWindowStateChanged: Boolean,
            isContentChanged: Boolean,
            isHighFreqScrollOrText: Boolean,
            isSettingsPackage: Boolean
        ): LockEventAction {
            if (isHighFreqScrollOrText) return LockEventAction.SKIP
            if (isWindowStateChanged) return LockEventAction.EVALUATE_LOCK_AND_TAMPER
            if (isContentChanged && isSettingsPackage) return LockEventAction.ANTI_TAMPER_SCAN_ONLY
            return LockEventAction.SKIP
        }

        private val processPolicyVersion = AtomicLong(0L)

        @Volatile
        private var processCachedSnapshot: CachedLockSnapshot = CachedLockSnapshot()

        fun getProcessCachedSnapshot(): CachedLockSnapshot = processCachedSnapshot

        fun getProcessPolicyVersion(): Long = processPolicyVersion.get()

        fun defaultApplyPosix0600(file: File) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    Os.chmod(file.absolutePath, 384) // 0600 owner rw only
                }
            }
        }

        /**
         * Strictly orders temp-file creation -> 0600 chmod BEFORE writing bytes -> atomic rename -> 0600 chmod,
         * cleaning up the .tmp file on any failure. Accepts injected chmodFn for pure-JVM unit tests.
         */
        fun writeAtomicPrivateFileWithMode(
            target: File,
            content: String,
            chmodFn: (File) -> Unit = { defaultApplyPosix0600(it) },
            failBeforeRenameForTest: Boolean = false
        ): Boolean {
            if (failBeforeRenameForTest) {
                val tmp = File(target.parentFile, ".${target.name}.ferrite.tmp")
                return try {
                    target.parentFile?.let { if (!it.exists()) runCatching { it.mkdirs() } }
                    if (tmp.exists()) tmp.delete()
                    tmp.createNewFile()
                    chmodFn(tmp)
                    tmp.writeText(content, StandardCharsets.UTF_8)
                    throw IllegalStateException("Injected rename failure for test")
                } catch (_: Exception) {
                    false
                } finally {
                    runCatching { if (tmp.exists()) tmp.delete() }
                }
            }
            return SecretBoundaryGuard.writePrivate0600Atomic(
                target = target,
                text = content,
                chmodFn = { f, _ -> chmodFn(f) }
            )
        }

        const val APP_LOCK_DIR_NAME = "app_lock"
        const val FILE_CONFIG = "config.json"
        const val FILE_SECRETS = "secrets.json"
        const val FILE_ATTEMPT_LOG = "attempt_log.json"
        const val FILE_RULES = "rules.json"
        const val FILE_AUDIO_GUARD_SNAPSHOT = "audio_guard_snapshot.json"
        const val ANTI_TAMPER_GRACE_MS = 60_000L
        const val TEMP_STEALTH_UNLOCK_5M_MS = 5 * 60_000L
        const val PBKDF2_ITERATIONS = 310_000
        const val SALT_BYTES = 16
        const val KEY_BITS = 256
        const val MAX_LOCKOUT_MS = 10 * 60_000L
        const val MAX_ATTEMPT_LOG = 50
        const val MIN_PIN_LEN = 4
        const val MAX_PIN_LEN = 8
        const val MIN_PASSWORD_LEN = 4
        const val MIN_PATTERN_NODES = 4
        const val MOD_SETTINGS = "mod_settings"
        const val MOD_ZARCHIVER = "mod_zarchiver"
        const val MOD_SKETCH = "mod_sketch"
        const val MOD_GAME_HUB = "mod_game_hub"
        const val MOD_AI_CHAT = "mod_ai_chat"
        const val MOD_CLIPBOARD_VAULT = "mod_clipboard_vault"
        const val DEFAULT_STEALTH_TITLE = "Android security issue"
        const val DEFAULT_STEALTH_MESSAGE = "This app is not compatible with your device security policy."

        @Volatile
        private var processDuressSessionActive: Boolean = false

        @Volatile
        private var instance: AppLockManager? = null

        /** Process-wide non-destructive Duress Decoy facade flag (reset on lock/screen-off). */
        fun isDuressSessionActive(): Boolean = processDuressSessionActive

        /** Explicitly clears the process-wide Duress Decoy state (used on screen-off/lock/tests). */
        fun clearDuressSession() {
            processDuressSessionActive = false
            instance?.let { mgr ->
                synchronized(mgr.lock) {
                    mgr.duressSessionActive = false
                }
            }
        }

        /** Updates process-wide Duress Decoy state (primarily for pure-JVM regression tests). */
        fun setProcessDuressSessionForTest(active: Boolean) {
            processDuressSessionActive = active
        }

        fun getInstance(context: Context): AppLockManager {
            val existing = instance
            if (existing != null) return existing
            return synchronized(this) {
                instance ?: AppLockManager(
                    storageDir = File(context.applicationContext.noBackupFilesDir, APP_LOCK_DIR_NAME),
                    ownPackage = context.applicationContext.packageName
                ).also { instance = it }
            }
        }

        /**
         * Hard exclusion predicate delegating to SecretBoundaryGuard (covers app_lock/,
         * adb_identity/, and broker_registry/).
         */
        fun isExcludedPath(path: String?): Boolean {
            if (path.isNullOrBlank()) return false
            if (SecretBoundaryGuard.isExcludedPath(path)) return true
            val normalized = path.replace('\\', '/').lowercase(Locale.US).trim()
            return normalized.contains("no_backup/$APP_LOCK_DIR_NAME")
        }

        fun normalizeSecretInput(raw: String, mode: LockAuthMode): String? {
            val trimmed = raw.trim()
            return when (mode) {
                LockAuthMode.PIN -> {
                    val digits = trimmed.filter { it in '0'..'9' }
                    if (digits.length in MIN_PIN_LEN..MAX_PIN_LEN && digits.length == trimmed.length) digits else null
                }
                LockAuthMode.PASSWORD -> {
                    if (trimmed.length >= MIN_PASSWORD_LEN) trimmed else null
                }
                LockAuthMode.PATTERN -> {
                    val parsed = trimmed.split(',').mapNotNull { it.trim().toIntOrNull() }
                    val valid = normalizeAndValidatePattern(parsed) ?: return null
                    encodePattern(valid)
                }
            }
        }

        fun deriveSecretRecord(
            secret: String,
            mode: LockAuthMode,
            iterations: Int = PBKDF2_ITERATIONS,
            saltBytes: ByteArray? = null
        ): SecretRecord {
            val salt = if (saltBytes != null && saltBytes.size >= 8) {
                saltBytes.copyOf()
            } else {
                ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }
            }
            val derived = pbkdf2(secret.toCharArray(), salt, iterations, KEY_BITS)
            val enc = Base64.getEncoder()
            return SecretRecord(
                saltBase64 = enc.encodeToString(salt),
                hashBase64 = enc.encodeToString(derived),
                iterations = iterations,
                mode = mode
            )
        }

        fun verifySecretRecord(candidate: String, record: SecretRecord): Boolean {
            return runCatching {
                val dec = Base64.getDecoder()
                val salt = dec.decode(record.saltBase64)
                val expected = dec.decode(record.hashBase64)
                val actual = pbkdf2(candidate.toCharArray(), salt, record.iterations, expected.size * 8)
                MessageDigest.isEqual(actual, expected)
            }.getOrDefault(false)
        }

        private fun pbkdf2(chars: CharArray, salt: ByteArray, iterations: Int, keyBits: Int): ByteArray {
            val spec = PBEKeySpec(chars, salt, iterations, keyBits)
            return try {
                SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            } finally {
                spec.clearPassword()
                chars.fill('\u0000')
            }
        }

        fun buildScrambledKeypadDigits(random: SecureRandom = SecureRandom()): List<Int> {
            val digits = (0..9).toMutableList()
            for (i in digits.size - 1 downTo 1) {
                val j = random.nextInt(i + 1)
                val tmp = digits[i]
                digits[i] = digits[j]
                digits[j] = tmp
            }
            return digits
        }

        /**
         * Validates a 3x3 pattern (indices 0..8), deduplicates consecutive/revisited nodes,
         * and auto-inserts skipped intermediate midpoint nodes (e.g., 0 -> 2 inserts 1).
         */
        fun normalizeAndValidatePattern(rawNodes: List<Int>): List<Int>? {
            if (rawNodes.isEmpty()) return null
            val out = ArrayList<Int>(9)
            for (node in rawNodes) {
                if (node !in 0..8) return null
                if (out.isEmpty()) {
                    out.add(node)
                    continue
                }
                val prev = out.last()
                if (prev == node) continue
                val mid = intermediatePatternNode(prev, node)
                if (mid != null && !out.contains(mid)) {
                    out.add(mid)
                }
                if (!out.contains(node)) {
                    out.add(node)
                }
            }
            return if (out.size >= MIN_PATTERN_NODES) out else null
        }

        fun intermediatePatternNode(a: Int, b: Int): Int? {
            if (a !in 0..8 || b !in 0..8 || a == b) return null
            val ar = a / 3
            val ac = a % 3
            val br = b / 3
            val bc = b % 3
            val dr = br - ar
            val dc = bc - ac
            return if (dr % 2 == 0 && dc % 2 == 0) {
                ((ar + dr / 2) * 3) + (ac + dc / 2)
            } else {
                null
            }
        }

        fun encodePattern(nodes: List<Int>): String = nodes.joinToString(",")

        fun computeLockoutDurationMs(failedAttempts: Int): Long = when {
            failedAttempts >= 15 -> 10 * 60_000L
            failedAttempts >= 10 -> 2 * 60_000L
            failedAttempts >= 5 -> 30_000L
            else -> 0L
        }

        /**
         * Reboot-safe monotonic lockout calculation:
         * clears lockout if elapsedRealtime went backward (device reboot) and clamps max to 10 min.
         */
        fun computeRemainingLockoutMs(
            nowElapsedMs: Long,
            lockoutSetElapsedMs: Long,
            lockoutUntilElapsedMs: Long
        ): Long {
            if (lockoutUntilElapsedMs <= 0L) return 0L
            if (lockoutSetElapsedMs > 0L && nowElapsedMs < lockoutSetElapsedMs) return 0L
            val raw = lockoutUntilElapsedMs - nowElapsedMs
            if (raw <= 0L) return 0L
            return raw.coerceAtMost(MAX_LOCKOUT_MS)
        }

        fun appendRedactedLogEntry(
            existing: List<AttemptLogEntry>,
            entry: AttemptLogEntry,
            maxEntries: Int = MAX_ATTEMPT_LOG
        ): List<AttemptLogEntry> {
            val safeMethod = entry.methodLabel
                .replace(Regex("[0-9]{4,}"), "[REDACTED]")
                .replace(Regex("(?i)(pin|pass|password|pattern|duress)\\s*[:=]\\s*\\S+"), "$1=[REDACTED]")
                .take(40)
            val cleaned = entry.copy(methodLabel = safeMethod.ifBlank { "auth" })
            val merged = existing + cleaned
            return if (merged.size > maxEntries) merged.takeLast(maxEntries) else merged
        }

        fun isCriticalSystemPackage(
            pkg: String,
            ownPackage: String,
            extraBlockedPackages: Set<String> = emptySet()
        ): Boolean {
            val clean = pkg.trim().lowercase(Locale.US)
            if (clean.isBlank()) return true
            if (ownPackage.isNotBlank() && clean == ownPackage.lowercase(Locale.US)) return true
            if (extraBlockedPackages.any { it.trim().lowercase(Locale.US) == clean }) return true
            val blockedExact = setOf(
                "com.android.systemui",
                "android",
                "com.android.phone",
                "com.android.server.telecom",
                "com.android.incallui",
                "com.android.dialer",
                "com.google.android.dialer",
                "com.android.emergency",
                "com.android.launcher",
                "com.android.launcher2",
                "com.android.launcher3",
                "com.google.android.apps.nexuslauncher",
                "com.miui.home",
                "com.sec.android.app.launcher",
                "com.oneplus.launcher",
                "com.oppo.launcher"
            )
            if (blockedExact.contains(clean)) return true
            return clean.contains("emergency") || clean.endsWith(".systemui")
        }

        fun isStealthMode(mode: ProtectionMode): Boolean =
            mode == ProtectionMode.STEALTH_FAKE_CRASH || mode == ProtectionMode.STEALTH_CUSTOM_MESSAGE

        fun getDefaultLockAuthModeForRule(rule: AppRule): LockAuthMode = when (rule.protectionMode) {
            ProtectionMode.CUSTOM_PASSWORD -> LockAuthMode.PASSWORD
            ProtectionMode.CUSTOM_PATTERN -> LockAuthMode.PATTERN
            else -> LockAuthMode.PIN
        }

        fun sanitizeStealthText(raw: String?, fallback: String, maxLen: Int = 200): String {
            val cleaned = raw.orEmpty()
                .replace(Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F]"), "")
                .trim()
            return (if (cleaned.isBlank()) fallback else cleaned).take(maxLen)
        }

        fun isTemporaryStealthUnlockActive(rule: AppRule, nowElapsedMs: Long): Boolean {
            if (!isStealthMode(rule.protectionMode)) return false
            if (rule.tempUnlockUntilScreenOff) return true
            val until = rule.tempUnlockUntilElapsedMs
            if (until <= 0L) return false
            if (rule.tempUnlockSetElapsedMs > 0L && nowElapsedMs < rule.tempUnlockSetElapsedMs) {
                return false // Device rebooted -> re-arm stealth block
            }
            return nowElapsedMs < until && (until - nowElapsedMs) <= 24 * 60 * 60_000L
        }

        fun shouldInterceptAppRule(rule: AppRule, nowElapsedMs: Long): Boolean {
            if (!rule.enabled) return false
            if (isStealthMode(rule.protectionMode)) {
                return !isTemporaryStealthUnlockActive(rule, nowElapsedMs)
            }
            val lastAt = rule.lastUnlockedAtElapsedMs
            if (lastAt <= 0L) return true
            if (rule.lastUnlockedSetElapsedMs > 0L && nowElapsedMs < rule.lastUnlockedSetElapsedMs) {
                return true // Device rebooted -> require unlock
            }
            val elapsedSinceUnlock = (nowElapsedMs - lastAt).coerceAtLeast(0L)
            return if (rule.relockTimeoutMs <= 0L) {
                elapsedSinceUnlock >= 3_000L // Immediate with short bounce buffer for window flicker
            } else {
                elapsedSinceUnlock >= rule.relockTimeoutMs
            }
        }

        /**
         * Closes IME keyboard, SystemUI shade/HUD, and LockAuthActivity trampoline bypass holes.
         */
        fun isIgnoredForegroundWindow(
            pkgName: String,
            ownPkg: String,
            windowTypeIsIme: Boolean,
            imePackages: Set<String>
        ): Boolean {
            if (windowTypeIsIme) return true
            val clean = pkgName.trim().lowercase(Locale.US)
            if (clean.isBlank()) return true
            if (clean == "com.android.systemui" || clean.endsWith(".systemui")) return true
            if (ownPkg.isNotBlank() && clean == ownPkg.lowercase(Locale.US)) return true
            if (imePackages.any { it.trim().lowercase(Locale.US) == clean }) return true
            return false
        }

        /**
         * Targeted Anti-Tamper Guard matcher: ONLY triggers on com.android.settings screens
         * referencing FERRITE / ownPkg together with App Info / Force Stop / Uninstall / Accessibility context.
         */
        fun isTargetedAntiTamperScreen(pkgName: String, windowText: String, ownPkg: String): Boolean {
            if (!pkgName.trim().equals("com.android.settings", ignoreCase = true)) return false
            val text = windowText.lowercase(Locale.US)
            val referencesApp = text.contains("ferrite") || (ownPkg.isNotBlank() && text.contains(ownPkg.lowercase(Locale.US)))
            if (!referencesApp) return false
            val dangerHints = listOf(
                "app info",
                "force stop",
                "uninstall",
                "clear data",
                "clear storage",
                "accessibility",
                "use ferrite",
                "turn off"
            )
            return dangerHints.any { text.contains(it) }
        }

        fun isAntiTamperGraceActive(nowElapsedMs: Long, setElapsedMs: Long, untilElapsedMs: Long): Boolean {
            if (untilElapsedMs <= 0L) return false
            if (setElapsedMs > 0L && nowElapsedMs < setElapsedMs) return false
            return nowElapsedMs < untilElapsedMs && (untilElapsedMs - nowElapsedMs) <= 120_000L
        }

        fun isValidForceStopTarget(
            pkgName: String,
            ownPkg: String,
            validator: (String) -> Boolean,
            extraBlockedPackages: Set<String> = emptySet()
        ): Boolean {
            val clean = pkgName.trim()
            if (!validator(clean)) return false
            if (isCriticalSystemPackage(clean, ownPkg, extraBlockedPackages)) return false
            return true
        }

        fun buildSafeForceStopCommand(
            pkgName: String,
            ownPkg: String,
            validator: (String) -> Boolean,
            quoter: (String) -> String,
            extraBlockedPackages: Set<String> = emptySet()
        ): String? {
            if (!isValidForceStopTarget(pkgName, ownPkg, validator, extraBlockedPackages)) return null
            return "am force-stop ${quoter(pkgName.trim())}"
        }

        fun formatCountdownMmSs(remainingMs: Long): String {
            val totalSec = ((remainingMs + 999L) / 1000L).coerceAtLeast(0L)
            val mins = totalSec / 60L
            val secs = totalSec % 60L
            return String.format(Locale.US, "%02d:%02d", mins, secs)
        }
    }
}
