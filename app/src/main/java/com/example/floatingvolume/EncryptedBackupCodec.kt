package com.example.floatingvolume

import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Zero-dependency authenticated encryption (PBKDF2WithHmacSHA256 + AES/GCM/NoPadding),
 * selective backup section filtering, and visual import diff engine for .ferritebak files.
 */
object EncryptedBackupCodec {

    private const val MAGIC_HEADER = "FERRITEBAK_V1"
    private const val PBKDF2_ITERATIONS = 310_000
    private const val KEY_BITS = 256
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val GCM_TAG_BITS = 128

    enum class BackupSection(val label: String, val keys: List<String>) {
        PRESETS("Volume Presets", listOf("presets", "activePreset")),
        BT_RULES("BT Headset Rules", listOf("btDeviceRulesEnabled", "btDeviceRules")),
        PER_APP("Per-App Volume Rules & Exclusions", listOf("perAppRules", "excludedPackages")),
        HANDLE_STYLE("Handle, Orbs & Skin Style", listOf("widthDp", "heightDp", "transparencyPct", "colorHex", "darkTheme", "panelSkin", "aiOrbSkin")),
        SLIME_EVOLUTION("Slime Companion & XP", listOf("slimeXp", "slimeLevel", "slimeForm", "slimePersona")),
        SHORTCUTS_GESTURES("Gestures & Edge Shortcuts", listOf("gestureActions", "edgeGesturesEnabled", "assistiveMenuEnabled"))
    }

    data class DiffRow(
        val key: String,
        val currentValue: String,
        val incomingValue: String
    )

    fun encryptJsonPayload(plainJson: String, passphrase: String): String {
        require(passphrase.length >= 8) { "Passphrase must be at least 8 characters" }
        val rng = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also { rng.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { rng.nextBytes(it) }
        val key = deriveAesKey(passphrase, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        val aad = MAGIC_HEADER.toByteArray(Charsets.UTF_8)
        cipher.updateAAD(aad)
        val ciphertext = cipher.doFinal(plainJson.toByteArray(Charsets.UTF_8))

        val encoder = Base64.getEncoder()
        return JSONObject().apply {
            put("magic", MAGIC_HEADER)
            put("kdf", "PBKDF2WithHmacSHA256")
            put("iterations", PBKDF2_ITERATIONS)
            put("salt", encoder.encodeToString(salt))
            put("iv", encoder.encodeToString(iv))
            put("payload", encoder.encodeToString(ciphertext))
        }.toString(2)
    }

    fun isEncryptedBackupEnvelope(rawText: String): Boolean {
        val trimmed = rawText.trim()
        if (!trimmed.startsWith("{")) return false
        return runCatching {
            JSONObject(trimmed).optString("magic") == MAGIC_HEADER
        }.getOrDefault(false)
    }

    fun decryptJsonPayload(envelopeText: String, passphrase: String): String {
        val root = JSONObject(envelopeText.trim())
        if (root.optString("magic") != MAGIC_HEADER) {
            throw IllegalArgumentException("Not a valid .ferritebak encrypted envelope")
        }
        val kdf = root.optString("kdf", "PBKDF2WithHmacSHA256")
        if (kdf != "PBKDF2WithHmacSHA256") {
            throw IllegalArgumentException("Unsupported backup KDF: $kdf")
        }
        val iterations = root.optInt("iterations", PBKDF2_ITERATIONS).coerceIn(10_000, 600_000)
        val decoder = Base64.getDecoder()
        val salt = decoder.decode(root.getString("salt"))
        val iv = decoder.decode(root.getString("iv"))
        val ciphertext = decoder.decode(root.getString("payload"))
        require(salt.size == SALT_BYTES && iv.size == IV_BYTES && ciphertext.isNotEmpty()) {
            "Corrupt encrypted backup envelope"
        }

        val key = deriveAesKey(passphrase, salt, iterations)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(MAGIC_HEADER.toByteArray(Charsets.UTF_8))
        val plain = cipher.doFinal(ciphertext)
        return String(plain, Charsets.UTF_8)
    }

    fun filterSectionsJson(fullJson: String, includedSections: Set<BackupSection>): String {
        if (includedSections.size == BackupSection.values().size) return fullJson
        val root = JSONObject(fullJson)
        val out = JSONObject()
        for (metaKey in listOf("schemaVersion", "versionName", "versionCode", "exportedAt", "packageName", "appName")) {
            if (root.has(metaKey)) out.put(metaKey, root.get(metaKey))
        }
        for (sec in includedSections) {
            for (k in sec.keys) {
                if (root.has(k)) {
                    out.put(k, root.get(k))
                }
            }
        }
        // Preserve nested settings object if studio backup wrapper was used
        if (root.has("settings") && root.optJSONObject("settings") != null) {
            val inner = root.getJSONObject("settings")
            val filteredInner = JSONObject()
            for (sec in includedSections) {
                for (k in sec.keys) {
                    if (inner.has(k)) filteredInner.put(k, inner.get(k))
                }
            }
            out.put("settings", filteredInner)
        }
        return out.toString(2)
    }

    fun computeImportDiff(currentJson: String, incomingJson: String, limit: Int = 24): List<DiffRow> {
        val cur = runCatching { JSONObject(currentJson) }.getOrDefault(JSONObject())
        val inc = runCatching { JSONObject(incomingJson) }.getOrDefault(JSONObject())
        val rows = mutableListOf<DiffRow>()
        val keys = inc.keys()
        while (keys.hasNext() && rows.size < limit) {
            val key = keys.next()
            if (key == "exportedAt" || key == "schemaVersion" || key == "mcp_bearer_token") continue
            val incVal = summarizeJsonValue(inc.opt(key))
            val curVal = summarizeJsonValue(cur.opt(key))
            if (incVal != curVal) {
                rows.add(DiffRow(key, curVal, incVal))
            }
        }
        return rows
    }

    private fun summarizeJsonValue(v: Any?): String = when (v) {
        null -> "(absent)"
        is JSONArray -> "[${v.length()} items]"
        is JSONObject -> "{${v.length()} fields}"
        else -> v.toString().take(42)
    }

    private fun deriveAesKey(passphrase: String, salt: ByteArray, iterations: Int = PBKDF2_ITERATIONS): SecretKeySpec {
        val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        val chars = passphrase.toCharArray()
        val spec = PBEKeySpec(chars, salt, iterations, KEY_BITS)
        val encoded = try {
            factory.generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
            chars.fill('\u0000')
        }
        return try {
            SecretKeySpec(encoded, "AES")
        } finally {
            encoded.fill(0)
        }
    }
}
