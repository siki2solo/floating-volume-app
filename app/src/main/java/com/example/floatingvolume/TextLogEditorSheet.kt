package com.example.floatingvolume

import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Monospace text/config/log viewer & inline editor capped at 2 MB with binary/NUL sniffing,
 * search, copy-all, read-only tier enforcement, and dual-tier atomic temp-file save.
 */
class TextLogEditorSheet(
    private val activity: Activity,
    private val isDarkThemeProvider: () -> Boolean,
    private val registerDialog: (Dialog) -> Unit,
    private val unregisterDialog: (Dialog) -> Unit
) {

    enum class LoadStatus {
        OK,
        TOO_LARGE,
        BINARY_DETECTED,
        ERROR
    }

    data class LoadResult(
        val status: LoadStatus,
        val text: String = "",
        val byteSize: Long = 0L,
        val message: String = ""
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "FerriteTextEditorIo").apply { isDaemon = true }
    }
    private val isClosed = AtomicBoolean(false)
    private var screenshotProtectionEnabled: Boolean = false
    private var activeDialog: Dialog? = null
    private var currentRepainter: ((Boolean) -> Unit)? = null

    private fun isActivitySafe(): Boolean = !activity.isFinishing && !activity.isDestroyed

    private fun applyWindowSecurity(d: Dialog) {
        val win = d.window ?: return
        if (screenshotProtectionEnabled) {
            win.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            win.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    fun setScreenshotProtection(enabled: Boolean) {
        screenshotProtectionEnabled = enabled
        activeDialog?.let { applyWindowSecurity(it) }
    }

    fun isShowing(): Boolean = activeDialog?.isShowing == true

    fun dismiss() {
        runCatching { activeDialog?.dismiss() }
        activeDialog = null
    }

    fun applyTheme(dark: Boolean) {
        if (!isActivitySafe()) return
        currentRepainter?.invoke(dark)
    }

    fun open(
        title: String,
        fullPath: String,
        isReadOnly: Boolean,
        tierBadge: String,
        byteSizeHint: Long,
        readBytes: () -> ByteArray,
        saveAtomicBytes: ((bytes: ByteArray, tempPath: String) -> String?)? = null,
        onSaved: () -> Unit = {}
    ) {
        if (!isActivitySafe()) return
        if (byteSizeHint > MAX_EDITOR_BYTES.toLong()) {
            Toast.makeText(
                activity,
                "File exceeds 2 MB editor cap (${formatBytes(byteSizeHint)})",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        val dark = isDarkThemeProvider()
        val bgHex = if (dark) "#0E0E12" else "#FFFFFF"
        val cardHex = if (dark) "#16161D" else "#F1F5F9"
        val strokeHex = if (dark) "#1E1E26" else "#E2E8F0"
        val textPrimary = Color.parseColor(if (dark) "#F2F2F5" else "#0F172A")
        val textMuted = Color.parseColor(if (dark) "#9CA3AF" else "#475569")

        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(makeRoundedBg(bgHex, strokeHex, 16f))
        applyWindowSecurity(dialog)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(12))
            layoutParams = ViewGroup.LayoutParams(
                (activity.resources.displayMetrics.widthPixels * 0.94f).toInt(),
                (activity.resources.displayMetrics.heightPixels * 0.86f).toInt()
            )
        }

        val headerTv = TextView(activity).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(textPrimary)
            maxLines = 1
        }
        val pathTv = TextView(activity).apply {
            text = "$tierBadge • $fullPath"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setTextColor(textMuted)
            maxLines = 2
            setPadding(0, dp(2), 0, dp(6))
        }
        root.addView(headerTv)
        root.addView(pathTv)

        val effectiveReadOnly = isReadOnly || saveAtomicBytes == null
        if (effectiveReadOnly) {
            val roBanner = TextView(activity).apply {
                text = "READ-ONLY • Edits disabled on $tierBadge"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(if (dark) "#FBBF24" else "#92400E"))
                background = makeRoundedBg(
                    if (dark) "#241B0A" else "#FEF3C7",
                    if (dark) "#92400E" else "#F59E0B",
                    8f
                )
                setPadding(dp(10), dp(6), dp(10), dp(6))
            }
            root.addView(roBanner, matchWrap(bottom = dp(6)))
        }

        // Search bar
        val searchRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val searchInput = EditText(activity).apply {
            hint = "Search text…"
            minHeight = dp(48)
            setSingleLine(true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(textPrimary)
            setHintTextColor(textMuted)
            background = makeRoundedBg(cardHex, strokeHex, 10f)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
        }
        val matchTv = TextView(activity).apply {
            text = "0 hits"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setTextColor(textMuted)
            minWidth = dp(56)
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        searchRow.addView(searchInput)
        searchRow.addView(matchTv)
        root.addView(searchRow, matchWrap(bottom = dp(8)))

        // Editor area
        val scroll = ScrollView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            background = makeRoundedBg(cardHex, strokeHex, 10f)
        }
        val editor = EditText(activity).apply {
            text.append("Loading…")
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(textPrimary)
            gravity = Gravity.TOP or Gravity.START
            background = null
            setPadding(dp(10), dp(10), dp(10), dp(10))
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isEnabled = false
            isFocusable = !effectiveReadOnly
            isFocusableInTouchMode = !effectiveReadOnly
            isCursorVisible = !effectiveReadOnly
        }
        scroll.addView(editor, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(scroll)

        val statusTv = TextView(activity).apply {
            text = "Reading file (max 2 MB)…"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setTextColor(textMuted)
            setPadding(0, dp(6), 0, dp(6))
        }
        root.addView(statusTv)

        // Bottom actions
        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnCopy = makeActionButton("Copy", dark, primary = false) {
            val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText(title, editor.text?.toString().orEmpty()))
            FerriteBannerHost.show(activity, "Copied to clipboard", tone = FerriteBannerHost.Tone.SUCCESS, isDark = isDarkThemeProvider())
        }
        val btnDigests = makeActionButton("Digests", dark, primary = false) {
            val bytes = editor.text?.toString().orEmpty().toByteArray(Charsets.UTF_8)
            val rep = ArchiveInspectorSheet.computeDigestsFromBytes(bytes)
            val digestLine = "CRC32 ${rep.crc32Hex} · MD5 ${rep.md5Hex.take(12)}… · SHA-256 ${rep.sha256Hex.take(16)}…"
            statusTv.text = digestLine
            val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("SHA-256", "SHA-256: ${rep.sha256Hex}\nMD5: ${rep.md5Hex}\nCRC32: ${rep.crc32Hex}"))
            FerriteBannerHost.show(activity, "SHA-256 copied: ${rep.sha256Hex.take(16)}…", tone = FerriteBannerHost.Tone.INFO, isDark = isDarkThemeProvider())
        }
        val btnSave = makeActionButton("Save", dark, primary = true) { }
        btnSave.isEnabled = false
        btnSave.visibility = if (effectiveReadOnly) View.GONE else View.VISIBLE
        var savedBaselineText: String = ""
        var isDirty = false
        var suppressDirtyCheck = false
        val requestCloseWithGuard = {
            if (!isDirty || effectiveReadOnly || isClosed.get()) {
                isDirty = false
                runCatching { dialog.dismiss() }
            } else if (isActivitySafe()) {
                FerriteDialogCompat.showDialog(
                    context = activity,
                    isDark = isDarkThemeProvider(),
                    title = "Discard unsaved changes?",
                    message = "Your edits have not been saved yet.",
                    positiveText = "Discard",
                    positiveDestructive = true,
                    onPositive = {
                        isDirty = false
                        runCatching { dialog.dismiss() }
                    },
                    negativeText = "Keep Editing"
                )
            } else {
                isDirty = false
                runCatching { dialog.dismiss() }
            }
        }
        val btnClose = makeActionButton("Close", dark, primary = false) {
            requestCloseWithGuard()
        }
        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnKeyListener { _, keyCode, event ->
            if (keyCode == android.view.KeyEvent.KEYCODE_BACK && event.action == android.view.KeyEvent.ACTION_UP && isDirty && !effectiveReadOnly && !isClosed.get()) {
                requestCloseWithGuard()
                true
            } else {
                false
            }
        }
        editor.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (suppressDirtyCheck || effectiveReadOnly) return
                isDirty = (s?.toString().orEmpty() != savedBaselineText)
                btnSave.text = if (isDirty) "Save *" else "Save"
            }
        })
        btnRow.addView(btnCopy, weighted(0.9f, dp(6)))
        btnRow.addView(btnDigests, weighted(1f, dp(6)))
        if (!effectiveReadOnly) {
            btnRow.addView(btnSave, weighted(1f, dp(6)))
        }
        btnRow.addView(btnClose, weighted(0.9f, 0))
        root.addView(btnRow, matchWrap())

        dialog.setContentView(root)
        val repaint: (Boolean) -> Unit = { d ->
            val rBg = if (d) "#0E0E12" else "#FFFFFF"
            val rCard = if (d) "#16161D" else "#F1F5F9"
            val rStroke = if (d) "#1E1E26" else "#E2E8F0"
            val rPri = Color.parseColor(if (d) "#F2F2F5" else "#0F172A")
            val rMut = Color.parseColor(if (d) "#9CA3AF" else "#475569")
            dialog.window?.setBackgroundDrawable(makeRoundedBg(rBg, rStroke, 16f))
            headerTv.setTextColor(rPri)
            pathTv.setTextColor(rMut)
            searchInput.setTextColor(rPri)
            searchInput.setHintTextColor(rMut)
            searchInput.background = makeRoundedBg(rCard, rStroke, 10f)
            matchTv.setTextColor(rMut)
            scroll.background = makeRoundedBg(rCard, rStroke, 10f)
            editor.setTextColor(rPri)
            statusTv.setTextColor(rMut)
            btnCopy.background = makeRoundedBg(rCard, if (d) "#262D40" else "#CBD5E1", 10f)
            btnCopy.setTextColor(rPri)
            btnDigests.background = makeRoundedBg(rCard, if (d) "#262D40" else "#CBD5E1", 10f)
            btnDigests.setTextColor(rPri)
            btnClose.background = makeRoundedBg(rCard, if (d) "#262D40" else "#CBD5E1", 10f)
            btnClose.setTextColor(rPri)
            btnSave.background = makeRoundedBg("#2563EB", "#3B82F6", 10f)
            btnSave.setTextColor(Color.WHITE)
        }
        activeDialog = dialog
        currentRepainter = repaint
        dialog.setOnDismissListener {
            isClosed.set(true)
            activeDialog = null
            currentRepainter = null
            unregisterDialog(dialog)
            runCatching { ioExecutor.shutdownNow() }
        }

        val highlightMatches = {
            val query = searchInput.text?.toString().orEmpty()
            val body = editor.text?.toString().orEmpty()
            val count = countMatches(body, query)
            matchTv.text = "$count hit${if (count == 1) "" else "s"}"
            if (query.isNotEmpty() && count > 0) {
                val idx = body.indexOf(query, ignoreCase = true)
                if (idx >= 0) {
                    runCatching { editor.setSelection(idx, (idx + query.length).coerceAtMost(body.length)) }
                }
            }
        }
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { highlightMatches() }
        })

        btnSave.setOnClickListener {
            if (effectiveReadOnly || saveAtomicBytes == null) return@setOnClickListener
            val payload = editor.text?.toString().orEmpty().toByteArray(Charsets.UTF_8)
            if (payload.size > MAX_EDITOR_BYTES) {
                Toast.makeText(activity, "Edited content exceeds 2 MB limit", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            val tempPath = buildAtomicTempPath(fullPath)
            if (tempPath == null) {
                Toast.makeText(activity, "Invalid target path", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            btnSave.isEnabled = false
            statusTv.text = "Saving atomically…"
            ioExecutor.execute {
                val err = runCatching { saveAtomicBytes(payload, tempPath) }
                    .getOrElse { it.message ?: it.javaClass.simpleName }
                mainHandler.post {
                    if (isClosed.get() || !dialog.isShowing) return@post
                    btnSave.isEnabled = true
                    if (err == null) {
                        savedBaselineText = String(payload, Charsets.UTF_8)
                        isDirty = false
                        btnSave.text = "Save"
                        statusTv.text = "Saved ${formatBytes(payload.size.toLong())} atomically"
                        Toast.makeText(activity, "Saved", Toast.LENGTH_SHORT).show()
                        onSaved()
                    } else {
                        statusTv.text = "Save failed: $err"
                        Toast.makeText(activity, "Save failed: $err", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

        if (!isActivitySafe()) return
        registerDialog(dialog)
        applyWindowSecurity(dialog)
        dialog.show()

        ioExecutor.execute {
            val loaded = runCatching {
                val bytes = readBytes()
                classifyAndDecodeBytes(bytes)
            }.getOrElse {
                LoadResult(LoadStatus.ERROR, message = it.message ?: it.javaClass.simpleName)
            }
            mainHandler.post {
                if (isClosed.get() || !dialog.isShowing) return@post
                when (loaded.status) {
                    LoadStatus.OK -> {
                        suppressDirtyCheck = true
                        savedBaselineText = loaded.text
                        isDirty = false
                        btnSave.text = "Save"
                        val ext = title.substringAfterLast('.', "").lowercase(Locale.ROOT)
                        if (loaded.text.length <= 262_144 && ext in setOf("json", "xml", "kt", "log", "md")) {
                            editor.setText(buildSyntaxSpannable(loaded.text, ext, isDarkThemeProvider()))
                        } else {
                            editor.setText(loaded.text)
                        }
                        suppressDirtyCheck = false
                        editor.isEnabled = true
                        btnSave.isEnabled = !effectiveReadOnly
                        statusTv.text = "${formatBytes(loaded.byteSize)} • ${loaded.text.count { it == '\n' } + 1} line(s) • UTF-8"
                    }
                    LoadStatus.TOO_LARGE, LoadStatus.BINARY_DETECTED, LoadStatus.ERROR -> {
                        editor.setText(loaded.message)
                        editor.isEnabled = false
                        btnSave.isEnabled = false
                        statusTv.text = loaded.message
                    }
                }
            }
        }
    }

    private fun buildSyntaxSpannable(src: String, ext: String, dark: Boolean): SpannableStringBuilder {
        val sb = SpannableStringBuilder(src)
        return runCatching {
            val keyColor = Color.parseColor(if (dark) "#22D3EE" else "#0284C7")
            val strColor = Color.parseColor(if (dark) "#34D399" else "#059669")
            val warnColor = Color.parseColor(if (dark) "#F87171" else "#DC2626")
            val pattern = when (ext) {
                "json" -> Regex("\"([^\"\\\\]|\\\\.)*\"\\s*:")
                "xml" -> Regex("</?[A-Za-z0-9_.:-]+|\\s[A-Za-z0-9_.:-]+=")
                "kt" -> Regex("\\b(fun|val|var|class|object|if|else|when|return|import|package|private|override|suspend)\\b")
                "log" -> Regex("(?m)^.*\\b(ERROR|FATAL|Exception|FAIL|WARN)\\b.*$")
                else -> Regex("(?m)^#{1,4}\\s+.*$")
            }
            var count = 0
            for (m in pattern.findAll(src)) {
                if (count++ > 1500) break
                val col = when {
                    ext == "log" -> warnColor
                    ext == "json" -> keyColor
                    ext == "xml" && m.value.startsWith(" ") -> strColor
                    else -> keyColor
                }
                sb.setSpan(ForegroundColorSpan(col), m.range.first, m.range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            sb
        }.getOrElse { SpannableStringBuilder(src) }
    }

    private fun makeActionButton(label: String, dark: Boolean, primary: Boolean, onClick: () -> Unit): Button {
        return Button(activity).apply {
            isAllCaps = false
            text = label
            minWidth = 0
            minHeight = dp(48)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(null, Typeface.BOLD)
            background = if (primary) {
                makeRoundedBg("#2563EB", "#3B82F6", 10f)
            } else {
                makeRoundedBg(if (dark) "#1A1A24" else "#F1F5F9", if (dark) "#2C2C3C" else "#CBD5E1", 10f)
            }
            setTextColor(if (primary) Color.WHITE else Color.parseColor(if (dark) "#E2E8F0" else "#0F172A"))
            setOnClickListener { onClick() }
        }
    }

    private fun weighted(w: Float, endMargin: Int) =
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, w).apply { marginEnd = endMargin }

    private fun matchWrap(top: Int = 0, bottom: Int = 0) =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = top
            bottomMargin = bottom
        }

    private fun makeRoundedBg(fillHex: String, strokeHex: String, radiusDp: Float) =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * activity.resources.displayMetrics.density
            setColor(Color.parseColor(fillHex))
            setStroke(dp(1), Color.parseColor(strokeHex))
        }

    private fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).toInt().coerceAtLeast(1)

    private fun formatBytes(bytes: Long): String {
        val b = bytes.coerceAtLeast(0L)
        return when {
            b >= 1024L * 1024L -> String.format(Locale.US, "%.2f MB", b / (1024.0 * 1024.0))
            b >= 1024L -> String.format(Locale.US, "%.1f KB", b / 1024.0)
            else -> "$b B"
        }
    }

    companion object {
        const val MAX_EDITOR_BYTES = 2 * 1024 * 1024 // Strict 2 MB cap
        private const val BINARY_SAMPLE_BYTES = 8 * 1024

        private val TEXT_EXTENSIONS = setOf(
            "txt", "log", "json", "xml", "yaml", "yml", "ini", "cfg", "conf",
            "prop", "properties", "sh", "md", "csv", "tsv", "toml", "gradle",
            "kts", "kt", "java", "py", "js", "ts", "html", "css", "sql", "rc"
        )

        /** Checks strictly whether byteSize is within the 2 MB editor cap. */
        fun validateEditableSize(sizeBytes: Long): Boolean =
            sizeBytes in 0L..MAX_EDITOR_BYTES.toLong()

        /** Detects NUL bytes or excessive binary control characters inside a sample prefix. */
        fun isLikelyBinary(bytes: ByteArray): Boolean {
            if (bytes.isEmpty()) return false
            val sampleLen = bytes.size.coerceAtMost(BINARY_SAMPLE_BYTES)
            var controlCount = 0
            for (i in 0 until sampleLen) {
                val b = bytes[i].toInt() and 0xFF
                if (b == 0x00) return true
                val isWhitespace = b == 0x09 || b == 0x0A || b == 0x0D
                if (!isWhitespace && (b < 0x20 || b == 0x7F)) {
                    controlCount++
                }
            }
            return controlCount.toDouble() / sampleLen.toDouble() > 0.30
        }

        /** Pure-JVM load classifier enforcing 2 MB cap and binary/NUL sniff. */
        fun classifyAndDecodeBytes(bytes: ByteArray): LoadResult {
            if (!validateEditableSize(bytes.size.toLong())) {
                return LoadResult(
                    status = LoadStatus.TOO_LARGE,
                    byteSize = bytes.size.toLong(),
                    message = "File exceeds 2 MB editor limit (${bytes.size} bytes). Use Copy/External Viewer instead."
                )
            }
            if (isLikelyBinary(bytes)) {
                return LoadResult(
                    status = LoadStatus.BINARY_DETECTED,
                    byteSize = bytes.size.toLong(),
                    message = "Binary content detected (NUL/control bytes). Text editor disabled for safety."
                )
            }
            return LoadResult(
                status = LoadStatus.OK,
                text = String(bytes, Charsets.UTF_8),
                byteSize = bytes.size.toLong()
            )
        }

        /** Builds atomic sibling temp path (<file>.ferrite_tmp), rejecting blank or NUL paths. */
        fun buildAtomicTempPath(targetPath: String): String? {
            if (targetPath.isBlank() || targetPath.contains('\u0000') || targetPath.endsWith("/")) return null
            return "${targetPath}.ferrite_tmp"
        }

        fun isLikelyTextOrLogExtension(fileName: String): Boolean {
            val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
            return TEXT_EXTENSIONS.contains(ext)
        }

        fun countMatches(text: String, query: String): Int {
            if (query.isEmpty() || text.isEmpty()) return 0
            val lowerText = text.lowercase(Locale.ROOT)
            val lowerQuery = query.lowercase(Locale.ROOT)
            var count = 0
            var idx = 0
            while (true) {
                val found = lowerText.indexOf(lowerQuery, idx)
                if (found < 0) break
                count++
                idx = found + lowerQuery.length
            }
            return count
        }
    }
}
