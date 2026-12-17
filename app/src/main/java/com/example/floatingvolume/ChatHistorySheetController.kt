package com.example.floatingvolume

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * Modular AMOLED / Light bottom sheet for browsing, searching, renaming, and deleting
 * offline Chat sessions stored in SQLite DB v4 (AsmChatRagStore).
 */
class ChatHistorySheetController(
    private val context: Context,
    private val store: AsmChatRagStore,
    private val isDarkThemeProvider: () -> Boolean,
    private val getActiveSessionId: () -> String,
    private val onSelectSession: (AsmChatSession) -> Unit,
    private val onCreateNewSession: () -> Unit,
    private val onSessionRenamed: (sessionId: String, newTitle: String) -> Unit,
    private val onDeleteSession: (sessionId: String) -> Unit,
    private val onExportSession: (session: AsmChatSession, format: DataExportHubController.SingleChatFormat) -> Unit = { _, _ -> }
) {
    private var activeDialog: Dialog? = null
    private val activeSubDialogs = java.util.concurrent.CopyOnWriteArrayList<Dialog>()
    private var listContainer: LinearLayout? = null
    private var currentQuery: String = ""

    private fun isUiAlive(): Boolean {
        val act = context as? Activity ?: return true
        return !act.isFinishing && !act.isDestroyed
    }

    private fun trackSubDialog(dialog: Dialog) {
        if (!isUiAlive()) {
            runCatching { dialog.dismiss() }
            return
        }
        activeSubDialogs.add(dialog)
        dialog.setOnDismissListener { activeSubDialogs.remove(dialog) }
    }

    private val isDark: Boolean get() = isDarkThemeProvider()
    private val colorCard: Int get() = if (isDark) 0xFF0E0E12.toInt() else 0xFFFFFFFF.toInt()
    private val colorSurface: Int get() = if (isDark) 0xFF16161D.toInt() else 0xFFF1F5F9.toInt()
    private val colorBorder: Int get() = if (isDark) 0xFF1E1E26.toInt() else 0xFFE2E8F0.toInt()
    private val colorText: Int get() = if (isDark) 0xFFF2F2F5.toInt() else 0xFF0F172A.toInt()
    private val colorMuted: Int get() = if (isDark) 0xFF9CA3AF.toInt() else 0xFF64748B.toInt()
    private val colorMutedBright: Int get() = if (isDark) 0xFFD1D5DB.toInt() else 0xFF334155.toInt()
    private val colorCyan: Int get() = if (isDark) 0xFF00E5FF.toInt() else 0xFF0284C7.toInt()
    private val colorAccent: Int get() = if (isDark) 0xFF1D4ED8.toInt() else 0xFF2563EB.toInt()
    private val colorActiveBg: Int get() = if (isDark) 0xFF0A1420.toInt() else 0xFFEFF6FF.toInt()
    private val colorDangerText: Int get() = if (isDark) 0xFFF87171.toInt() else 0xFFDC2626.toInt()
    private val colorDangerBg: Int get() = if (isDark) 0xFF1A1114.toInt() else 0xFFFEF2F2.toInt()
    private val colorDangerBorder: Int get() = if (isDark) 0xFF3F1D24.toInt() else 0xFFFECACA.toInt()

    fun show() {
        if (!isUiAlive()) return
        dismiss()
        currentQuery = ""
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCanceledOnTouchOutside(true)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = makeTopRoundedDrawable(colorCard, colorBorder, 20)
            setPadding(dp(16), dp(10), dp(16), dp(18))
        }

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bottom = insets.getInsets(
                WindowInsetsCompat.Type.navigationBars() or WindowInsetsCompat.Type.ime()
            ).bottom
            v.setPadding(dp(16), dp(10), dp(16), dp(18) + bottom)
            insets
        }

        // Drag handle
        root.addView(View(context).apply {
            background = makeRoundDrawable(colorBorder, colorBorder, 4)
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(12)
            }
        })

        // Header row
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }
        }
        header.addView(TextView(context).apply {
            text = "Offline Chats"
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(TextView(context).apply {
            text = "+ New Chat"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = makeRoundDrawable(colorAccent, colorAccent, 12)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(8)
            }
            setOnClickListener {
                dismiss()
                onCreateNewSession()
            }
        })
        header.addView(TextView(context).apply {
            text = "✕"
            setTextColor(colorMutedBright)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
            minWidth = dp(48)
            minHeight = dp(48)
            background = makeRoundDrawable(colorSurface, colorBorder, 12)
            setOnClickListener { dismiss() }
        })
        root.addView(header)

        // Search filter box
        val searchBox = EditText(context).apply {
            hint = "Search chats by title or message..."
            setHintTextColor(colorMuted)
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setSingleLine(true)
            minHeight = dp(48)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = makeRoundDrawable(colorSurface, colorBorder, 12)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(12)
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    currentQuery = s?.toString()?.trim().orEmpty()
                    renderSessionCards()
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }
        root.addView(searchBox)

        // Scrollable session list
        val maxListHeight = (context.resources.displayMetrics.heightPixels * 0.56f).toInt().coerceAtLeast(dp(220))
        val scroll = ScrollView(context).apply {
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val listCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        listContainer = listCol
        scroll.addView(listCol)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxListHeight))

        renderSessionCards()

        dialog.setContentView(root)
        dialog.setOnDismissListener {
            if (activeDialog == dialog) {
                activeDialog = null
                listContainer = null
            }
        }
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        activeDialog = dialog
        dialog.show()
    }

    fun dismiss() {
        activeSubDialogs.forEach { d -> runCatching { if (d.isShowing) d.dismiss() } }
        activeSubDialogs.clear()
        runCatching { activeDialog?.dismiss() }
        activeDialog = null
        listContainer = null
    }

    private fun renderSessionCards() {
        val container = listContainer ?: return
        container.removeAllViews()
        val activeId = getActiveSessionId()
        val allSessions = store.listSessions()
        val filtered = if (currentQuery.isBlank()) {
            allSessions
        } else {
            val q = currentQuery.lowercase()
            allSessions.filter {
                it.title.lowercase().contains(q) || it.lastMessagePreview.lowercase().contains(q)
            }
        }

        if (filtered.isEmpty()) {
            container.addView(TextView(context).apply {
                text = if (currentQuery.isBlank()) "No offline chats yet. Tap + New Chat to begin." else "No chats match '$currentQuery'."
                setTextColor(colorMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(dp(4), dp(16), dp(4), dp(16))
            })
            return
        }

        filtered.forEach { session ->
            val isActive = session.id == activeId
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = makeRoundDrawable(
                    if (isActive) colorActiveBg else colorSurface,
                    if (isActive) colorCyan else colorBorder,
                    14
                )
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(8)
                }
                setOnClickListener {
                    dismiss()
                    onSelectSession(session)
                }
            }

            val topRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            topRow.addView(TextView(context).apply {
                text = session.title
                setTextColor(if (isActive) colorCyan else colorText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                }
            })
            topRow.addView(TextView(context).apply {
                val activeTag = if (isActive) "Active · " else ""
                text = "$activeTag${session.messageCount} msgs · ${formatRelativeTime(session.updatedAtMs)}"
                setTextColor(if (isActive) colorCyan else colorMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                typeface = Typeface.MONOSPACE
                fontFeatureSettings = "tnum"
            })
            card.addView(topRow)

            // 1-line last-message preview snippet
            card.addView(TextView(context).apply {
                text = session.lastMessagePreview.ifBlank { "No messages yet — tap to open" }
                setTextColor(colorMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(4), 0, dp(8))
            })

            // Action row: Export + Rename + Delete (48dp touch targets)
            val actionRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
            }
            actionRow.addView(TextView(context).apply {
                text = "Export"
                setTextColor(colorCyan)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                minHeight = dp(48)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                background = makeRoundDrawable(colorActiveBg, colorCyan, 10)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(8)
                }
                setOnClickListener { openExportFormatChooser(session) }
            })
            actionRow.addView(TextView(context).apply {
                text = "Rename"
                setTextColor(colorMutedBright)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                minHeight = dp(48)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                background = makeRoundDrawable(colorCard, colorBorder, 10)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = dp(8)
                }
                setOnClickListener { openRenameDialog(session) }
            })
            actionRow.addView(TextView(context).apply {
                text = "Delete"
                setTextColor(colorDangerText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                minHeight = dp(48)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                background = makeRoundDrawable(colorDangerBg, colorDangerBorder, 10)
                setOnClickListener { confirmDeleteDialog(session) }
            })
            card.addView(actionRow)
            container.addView(card)
        }
    }

    private fun openExportFormatChooser(session: AsmChatSession) {
        if (!isUiAlive()) return
        val chooser = Dialog(context)
        chooser.requestWindowFeature(Window.FEATURE_NO_TITLE)
        chooser.setCanceledOnTouchOutside(true)

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(16))
            background = makeRoundDrawable(colorCard, colorBorder, 18)
        }
        root.addView(TextView(context).apply {
            text = "Export Offline Chat"
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
            typeface = Typeface.DEFAULT_BOLD
        })
        root.addView(TextView(context).apply {
            val countText = if (session.messageCount == 0) "Empty session" else "${session.messageCount} messages"
            text = "${session.title.ifBlank { "Offline Chat" }} · $countText"
            setTextColor(colorMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(0, dp(4), 0, dp(12))
        })

        fun addFormatOption(
            title: String,
            subtitle: String,
            highlight: Boolean,
            format: DataExportHubController.SingleChatFormat
        ) {
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                minimumHeight = dp(48)
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = makeRoundDrawable(
                    if (highlight) colorActiveBg else colorSurface,
                    if (highlight) colorCyan else colorBorder,
                    12
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
                setOnClickListener {
                    runCatching { chooser.dismiss() }
                    if (isUiAlive()) {
                        onExportSession(session, format)
                    }
                }
            }
            card.addView(TextView(context).apply {
                text = title
                setTextColor(if (highlight) colorCyan else colorText)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.DEFAULT_BOLD
            })
            card.addView(TextView(context).apply {
                text = subtitle
                setTextColor(colorMuted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setPadding(0, dp(3), 0, 0)
            })
            root.addView(card)
        }

        addFormatOption(
            title = "Markdown Transcript (.md)",
            subtitle = "Readable document with timestamps, roles, <think> traces & tok/s",
            highlight = true,
            format = DataExportHubController.SingleChatFormat.MARKDOWN
        )
        addFormatOption(
            title = "Structured JSON (.json)",
            subtitle = "Streamed machine-readable record with full message metadata",
            highlight = false,
            format = DataExportHubController.SingleChatFormat.JSON
        )

        root.addView(TextView(context).apply {
            text = "Cancel"
            setTextColor(colorMutedBright)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(48)
            background = makeRoundDrawable(colorSurface, colorBorder, 12)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
            setOnClickListener { runCatching { chooser.dismiss() } }
        })

        chooser.setContentView(root)
        trackSubDialog(chooser)
        chooser.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout((context.resources.displayMetrics.widthPixels * 0.90f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
            setDimAmount(0.66f)
        }
        runCatching { chooser.show() }.onFailure { activeSubDialogs.remove(chooser) }
    }

    private fun openRenameDialog(session: AsmChatSession) {
        val input = EditText(context).apply {
            setText(session.title)
            setSelection(text.length)
            hint = "Chat title"
            setSingleLine(true)
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        AlertDialog.Builder(context, alertDialogTheme())
            .setTitle("Rename Chat")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val next = input.text.toString().trim()
                if (next.isNotEmpty() && store.renameSession(session.id, next)) {
                    onSessionRenamed(session.id, next)
                    renderSessionCards()
                    Toast.makeText(context, "Chat renamed", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmDeleteDialog(session: AsmChatSession) {
        AlertDialog.Builder(context, alertDialogTheme())
            .setTitle("Delete Chat?")
            .setMessage("Remove '${session.title}' and its ${session.messageCount} messages?")
            .setPositiveButton("Delete") { _, _ ->
                onDeleteSession(session.id)
                renderSessionCards()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun formatRelativeTime(tsMs: Long): String {
        val diff = (System.currentTimeMillis() - tsMs).coerceAtLeast(0L)
        val mins = diff / 60_000L
        val hours = mins / 60L
        val days = hours / 24L
        return when {
            mins < 1L -> "now"
            mins < 60L -> "${mins}m"
            hours < 24L -> "${hours}h"
            else -> "${days}d"
        }
    }

    private fun alertDialogTheme(): Int =
        if (isDark) android.R.style.Theme_DeviceDefault_Dialog_Alert
        else android.R.style.Theme_DeviceDefault_Light_Dialog_Alert

    private fun makeRoundDrawable(fillColor: Int, strokeColor: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(fillColor)
            setStroke(dp(1), strokeColor)
            cornerRadius = dp(radiusDp).toFloat()
        }

    private fun makeTopRoundedDrawable(fillColor: Int, strokeColor: Int, radiusDp: Int): GradientDrawable {
        val r = dp(radiusDp).toFloat()
        return GradientDrawable().apply {
            setColor(fillColor)
            setStroke(dp(1), strokeColor)
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }
    }

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()
}
