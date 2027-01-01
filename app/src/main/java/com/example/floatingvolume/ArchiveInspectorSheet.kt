package com.example.floatingvolume

import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.CRC32
import java.util.zip.ZipInputStream

/**
 * Pure-Kotlin digest, APK inspection, split-volume planner, and RAM-only
 * session archive password cache shared by ZArchiverController and TextLogEditorSheet.
 */
object ArchiveInspectorSheet {

    data class DigestReport(
        val crc32Hex: String,
        val md5Hex: String,
        val sha1Hex: String,
        val sha256Hex: String,
        val byteSize: Long
    )

    data class ApkInspectReport(
        val packageName: String,
        val versionName: String,
        val versionCode: Long,
        val minSdk: Int,
        val targetSdk: Int,
        val permissions: List<String>,
        val signerSha256: String
    )

    private val sessionPasswords = ConcurrentHashMap<String, String>()

    fun putSessionPassword(cacheKey: String, password: String) {
        if (cacheKey.isBlank() || password.isEmpty()) return
        sessionPasswords[cacheKey] = password
    }

    fun getSessionPassword(cacheKey: String): String? {
        if (cacheKey.isBlank()) return null
        return sessionPasswords[cacheKey]
    }

    fun clearSessionPasswords() {
        sessionPasswords.clear()
    }

    fun computeDigestsFromBytes(bytes: ByteArray): DigestReport {
        val crc = CRC32().apply { update(bytes) }
        val md5 = MessageDigest.getInstance("MD5").digest(bytes)
        val sha1 = MessageDigest.getInstance("SHA-1").digest(bytes)
        val sha256 = MessageDigest.getInstance("SHA-256").digest(bytes)
        return DigestReport(
            crc32Hex = String.format(Locale.US, "%08x", crc.value),
            md5Hex = toHex(md5),
            sha1Hex = toHex(sha1),
            sha256Hex = toHex(sha256),
            byteSize = bytes.size.toLong()
        )
    }

    fun computeDigestsForFile(file: File): DigestReport? {
        if (!file.exists() || !file.isFile || !file.canRead()) return null
        return runCatching {
            val crc = CRC32()
            val md5 = MessageDigest.getInstance("MD5")
            val sha1 = MessageDigest.getInstance("SHA-1")
            val sha256 = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(64 * 1024)
            FileInputStream(file).use { fis ->
                while (true) {
                    val read = fis.read(buf)
                    if (read <= 0) break
                    crc.update(buf, 0, read)
                    md5.update(buf, 0, read)
                    sha1.update(buf, 0, read)
                    sha256.update(buf, 0, read)
                }
            }
            DigestReport(
                crc32Hex = String.format(Locale.US, "%08x", crc.value),
                md5Hex = toHex(md5.digest()),
                sha1Hex = toHex(sha1.digest()),
                sha256Hex = toHex(sha256.digest()),
                byteSize = file.length()
            )
        }.getOrNull()
    }

    fun computeSplitVolumeCount(totalBytes: Long, partSizeBytes: Long): Int {
        if (totalBytes <= 0L) return 1
        val safePart = partSizeBytes.coerceAtLeast(1L)
        return (((totalBytes - 1L) / safePart) + 1L).toInt().coerceAtLeast(1)
    }

    fun parseApkSummaryLines(report: ApkInspectReport): List<String> {
        val out = mutableListOf<String>()
        out.add("Package: ${report.packageName}")
        out.add("Version: ${report.versionName} (${report.versionCode})")
        out.add("SDK Range: min ${report.minSdk} -> target ${report.targetSdk}")
        out.add("Signer SHA-256: ${report.signerSha256}")
        out.add("Permissions (${report.permissions.size}):")
        report.permissions.take(24).forEach { perm ->
            out.add("  • $perm")
        }
        if (report.permissions.size > 24) {
            out.add("  … +${report.permissions.size - 24} more")
        }
        return out
    }

    fun inspectApkFile(context: Context, apkFile: File): ApkInspectReport? {
        if (!apkFile.exists() || !apkFile.isFile) return null
        return runCatching {
            val pm = context.packageManager
            val flagsLong = PackageManager.GET_PERMISSIONS.toLong() or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    PackageManager.GET_SIGNING_CERTIFICATES.toLong()
                } else {
                    @Suppress("DEPRECATION")
                    PackageManager.GET_SIGNATURES.toLong()
                }
            val pkgInfo: PackageInfo? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.PackageInfoFlags.of(flagsLong))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(apkFile.absolutePath, flagsLong.toInt())
            }
            if (pkgInfo == null) return@runCatching null
            pkgInfo.applicationInfo?.let { ai ->
                ai.sourceDir = apkFile.absolutePath
                ai.publicSourceDir = apkFile.absolutePath
            }
            val verCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pkgInfo.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                pkgInfo.versionCode.toLong()
            }
            val signerBytes: ByteArray? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val si = pkgInfo.signingInfo
                val sigs = if (si?.hasMultipleSigners() == true) si.apkContentsSigners else si?.signingCertificateHistory
                sigs?.firstOrNull()?.toByteArray()
            } else {
                @Suppress("DEPRECATION")
                pkgInfo.signatures?.firstOrNull()?.toByteArray()
            }
            val signerSha = if (signerBytes != null) {
                toHex(MessageDigest.getInstance("SHA-256").digest(signerBytes)).uppercase(Locale.US)
            } else {
                "Unavailable"
            }
            val perms = pkgInfo.requestedPermissions?.toList().orEmpty()
            val appInfo = pkgInfo.applicationInfo
            ApkInspectReport(
                packageName = pkgInfo.packageName ?: apkFile.name,
                versionName = pkgInfo.versionName ?: "—",
                versionCode = verCode,
                minSdk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) appInfo?.minSdkVersion ?: 26 else 26,
                targetSdk = appInfo?.targetSdkVersion ?: 0,
                permissions = perms,
                signerSha256 = signerSha
            )
        }.getOrNull()
    }

    fun extractSingleZipEntry(zipFile: File, entryPath: String, destDir: File): Result<File> {
        return runCatching {
            if (!destDir.exists()) destDir.mkdirs()
            val canonicalDest = destDir.canonicalFile
            var extracted: File? = null
            ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (entry.name == entryPath && !entry.isDirectory) {
                        val safeName = entry.name.substringAfterLast('/').ifBlank { "entry.bin" }
                        val target = File(canonicalDest, safeName).canonicalFile
                        val allowedPrefix = canonicalDest.path + File.separator
                        if (!target.path.startsWith(allowedPrefix)) {
                            throw SecurityException("Zip slip blocked")
                        }
                        val maxExtractBytes = 256L * 1024L * 1024L
                        var totalRead = 0L
                        val buf = ByteArray(16 * 1024)
                        try {
                            target.outputStream().use { out ->
                                while (true) {
                                    val n = zis.read(buf)
                                    if (n < 0) break
                                    totalRead += n
                                    if (totalRead > maxExtractBytes) {
                                        throw SecurityException("Archive entry exceeds 256 MB safety cap")
                                    }
                                    out.write(buf, 0, n)
                                }
                            }
                        } catch (e: Exception) {
                            runCatching { if (target.exists()) target.delete() }
                            throw e
                        }
                        extracted = target
                        break
                    }
                }
            }
            extracted ?: throw IllegalStateException("Entry not found: $entryPath")
        }
    }

    fun openInspectorDialog(
        activity: Activity,
        file: File,
        isDark: Boolean,
        secureFlag: Boolean = false
    ): Dialog? {
        if (activity.isFinishing || activity.isDestroyed) return null
        val d = activity.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).toInt()
        val bg = Color.parseColor(if (isDark) "#0E0E12" else "#FFFFFF")
        val subBg = Color.parseColor(if (isDark) "#16161D" else "#F1F5F9")
        val stroke = Color.parseColor(if (isDark) "#1E1E26" else "#CBD5E1")
        val textPri = Color.parseColor(if (isDark) "#F2F2F5" else "#0F172A")
        val textMut = Color.parseColor(if (isDark) "#9CA3AF" else "#475569")
        val accent = Color.parseColor(if (isDark) "#06B6D4" else "#0891B2")

        val digests = computeDigestsForFile(file)
        val apkReport = if (file.name.lowercase(Locale.US).endsWith(".apk")) inspectApkFile(activity, file) else null

        val summary = buildString {
            appendLine("File: ${file.name}")
            if (digests != null) {
                appendLine("Size: ${digests.byteSize} bytes")
                appendLine("CRC32: ${digests.crc32Hex}")
                appendLine("MD5: ${digests.md5Hex}")
                appendLine("SHA-1: ${digests.sha1Hex}")
                appendLine("SHA-256: ${digests.sha256Hex}")
            }
            if (apkReport != null) {
                appendLine()
                parseApkSummaryLines(apkReport).forEach { appendLine(it) }
            }
        }

        val dialog = Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            if (secureFlag) {
                window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(16))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(18).toFloat()
                setColor(bg)
                setStroke(dp(1), stroke)
            }
        }
        root.addView(TextView(activity).apply {
            text = if (apkReport != null) "APK & Digest Inspector" else "File Checksum Inspector"
            setTextColor(textPri)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
            typeface = Typeface.DEFAULT_BOLD
        })
        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(320)).apply {
                topMargin = dp(10)
                bottomMargin = dp(12)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(subBg)
                setStroke(dp(1), stroke)
            }
        }
        scroll.addView(TextView(activity).apply {
            text = summary
            setTextColor(textPri)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setTextIsSelectable(true)
        })
        root.addView(scroll)

        val btnRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val btnCopy = TextView(activity).apply {
            text = "Copy Report"
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setTextColor(accent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(subBg)
                setStroke(dp(1), accent)
            }
            setOnClickListener {
                val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("Ferrite Inspector", summary))
                FerriteBannerHost.show(activity, "Inspector report copied", tone = FerriteBannerHost.Tone.SUCCESS, isDark = isDark)
            }
        }
        val btnClose = TextView(activity).apply {
            text = "Close"
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor("#2563EB"))
            }
            setOnClickListener { dialog.dismiss() }
        }
        btnRow.addView(btnCopy, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        btnRow.addView(btnClose, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(btnRow)

        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout((activity.resources.displayMetrics.widthPixels * 0.92f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        runCatching { dialog.show() }
        return dialog
    }

    private fun toHex(bytes: ByteArray): String =
        bytes.joinToString("") { b -> String.format(Locale.US, "%02x", b.toInt() and 0xFF) }
}
