package com.example.floatingvolume

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

data class ChatToolTraceItem(
    val toolName: String,
    val ok: Boolean,
    val durationMs: Long,
    val observation: String
)

/**
 * Modular ReAct UI helper for Full-Screen Chat:
 * - Step progress badge ("Step 1/4 · Running rag_search…")
 * - Deadlock-safe inline confirmation card with 90-second auto-decline timeout & unconditional
 *   release via cancelPendingConfirmation() (called on switchSession, stopAgent, and detach)
 * - Full-Chat UI Automation Guard card with 1-tap "Hand Off to Floating Orb"
 * - Collapsed completed tool trace summary ("Used N tools · X.Xs ▾")
 */
class ChatReActUiHelper(
    private val context: Context,
    private val isDarkThemeProvider: () -> Boolean
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeConfirmCallback: ((Boolean) -> Unit)? = null
    private var activeConfirmResolved = AtomicBoolean(true)
    private var activeConfirmStatusView: TextView? = null
    private var activeConfirmButtonsRow: LinearLayout? = null
    private var activeTimeoutRunnable: Runnable? = null

    private val isDark: Boolean get() = isDarkThemeProvider()
    private val colorSurface: Int get() = if (isDark) 0xFF16161D.toInt() else 0xFFF1F5F9.toInt()
    private val colorBorder: Int get() = if (isDark) 0xFF1E1E26.toInt() else 0xFFE2E8F0.toInt()
    private val colorText: Int get() = if (isDark) 0xFFF2F2F5.toInt() else 0xFF0F172A.toInt()
    private val colorMuted: Int get() = if (isDark) 0xFF9CA3AF.toInt() else 0xFF64748B.toInt()
    private val colorCyan: Int get() = if (isDark) 0xFF00E5FF.toInt() else 0xFF0284C7.toInt()
    private val colorReasoning: Int get() = if (isDark) 0xFFA78BFA.toInt() else 0xFF7C3AED.toInt()
    private val colorSuccess: Int get() = 0xFF10B981.toInt()
    private val colorWarning: Int get() = 0xFFF59E0B.toInt()
    private val colorAccent: Int get() = if (isDark) 0xFF1D4ED8.toInt() else 0xFF2563EB.toInt()

    /**
     * Unconditionally resolves any in-flight confirmation latch as declined (false)
     * so background ReAct threads can NEVER deadlock on switchSession / stopAgent / detach.
     */
    fun cancelPendingConfirmation(reason: String = "Cancelled") {
        activeTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        activeTimeoutRunnable = null
        val cb = activeConfirmCallback
        activeConfirmCallback = null
        if (activeConfirmResolved.compareAndSet(false, true)) {
            runCatching { cb?.invoke(false) }
            mainHandler.post {
                activeConfirmStatusView?.text = reason
                activeConfirmButtonsRow?.visibility = View.GONE
            }
        }
    }

    /**
     * Builds a compact live step badge inside the streaming card.
     */
    fun buildStepBadge(): TextView {
        return TextView(context).apply {
            text = "Step 1/4 · Thinking…"
            setTextColor(colorCyan)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = makeRoundDrawable(if (isDark) 0xFF09131D.toInt() else 0xFFE0F2FE.toInt(), colorCyan, 8)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6)
            }
        }
    }

    /**
     * Renders an inline AMOLED confirmation card inside the streaming container with a
     * 90-second auto-decline timer so background latches never hang indefinitely.
     */
    fun attachInlineConfirmationCard(
        host: LinearLayout,
        call: AgentToolCall,
        respond: (Boolean) -> Unit
    ) {
        cancelPendingConfirmation("Superseded")
        activeConfirmResolved.set(false)
        activeConfirmCallback = respond

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = makeRoundDrawable(if (isDark) 0xFF161024.toInt() else 0xFFF5F3FF.toInt(), colorWarning, 12)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        }
        val tvTitle = TextView(context).apply {
            text = "⚠ Confirm Agent Action · ${call.name}"
            setTextColor(colorWarning)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
        }
        val tvSummary = TextView(context).apply {
            text = call.summary
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(4), 0, dp(6))
        }
        val tvStatus = TextView(context).apply {
            text = "Auto-declines in 90s if unattended"
            setTextColor(colorMuted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setPadding(0, 0, 0, dp(8))
        }
        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        fun resolve(approved: Boolean, label: String) {
            if (!activeConfirmResolved.compareAndSet(false, true)) return
            activeTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            activeTimeoutRunnable = null
            activeConfirmCallback = null
            tvStatus.text = label
            tvStatus.setTextColor(if (approved) colorSuccess else colorMuted)
            btnRow.visibility = View.GONE
            respond(approved)
        }

        val btnApprove = TextView(context).apply {
            text = "Approve Action"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = makeRoundDrawable(colorAccent, colorAccent, 10)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(8)
            }
            setOnClickListener { resolve(true, "Approved ✓") }
        }
        val btnDecline = TextView(context).apply {
            text = "Decline"
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = makeRoundDrawable(colorSurface, colorBorder, 10)
            setOnClickListener { resolve(false, "Declined") }
        }
        btnRow.addView(btnApprove)
        btnRow.addView(btnDecline)
        card.addView(tvTitle)
        card.addView(tvSummary)
        card.addView(tvStatus)
        card.addView(btnRow)
        host.addView(card)

        activeConfirmStatusView = tvStatus
        activeConfirmButtonsRow = btnRow

        val timeoutTask = Runnable {
            resolve(false, "Timed out after 90s (auto-declined)")
        }
        activeTimeoutRunnable = timeoutTask
        mainHandler.postDelayed(timeoutTask, AgentToolEngine.CONFIRM_TIMEOUT_MS)
    }

    /**
     * Full-Chat UI Automation Guard Card:
     * Shown whenever ui_tap / ui_type / ui_scroll is requested while Ferrite's own Chat tab
     * is foregrounded, offering a 1-tap "Hand Off to Floating Orb" action.
     */
    fun buildOrbHandoffCard(call: AgentToolCall, onHandOffToOrb: () -> Unit): LinearLayout {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = makeRoundDrawable(if (isDark) 0xFF0A1420.toInt() else 0xFFF0F9FF.toInt(), colorCyan, 12)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        }
        card.addView(TextView(context).apply {
            text = "🛡 Full-Chat UI Guard · ${call.name}"
            setTextColor(colorCyan)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
        })
        card.addView(TextView(context).apply {
            text = "Blocked tapping Ferrite's own Chat screen. Hand off to the Floating Orb to run '${call.summary}' over your target app."
            setTextColor(colorText)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, dp(4), 0, dp(8))
        })
        card.addView(TextView(context).apply {
            text = "Hand Off to Floating Orb ↗"
            setTextColor(Color.BLACK)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = makeRoundDrawable(colorCyan, colorCyan, 10)
            setOnClickListener { onHandOffToOrb() }
        })
        return card
    }

    /**
     * Collapses completed ReAct tool steps into one expandable summary pill ("Used N tools · X.Xs ▾").
     */
    fun buildCollapsedToolTraceView(traces: List<ChatToolTraceItem>): LinearLayout {
        val totalSec = traces.sumOf { it.durationMs } / 1000.0
        val countLabel = if (traces.size == 1) "1 tool" else "${traces.size} tools"
        val summaryLine = String.format(Locale.US, "Used %s · %.1fs", countLabel, totalSec)

        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = makeRoundDrawable(if (isDark) 0xFF0A0D14.toInt() else 0xFFF8FAFC.toInt(), colorBorder, 10)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            }
        }
        val detailsCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(6), 0, 0)
        }
        traces.forEachIndexed { idx, item ->
            val icon = if (item.ok) "✓" else "✕"
            val rowText = String.format(
                Locale.US,
                "%d. %s %s (%dms) — %s",
                idx + 1,
                icon,
                item.toolName,
                item.durationMs,
                item.observation.replace("\n", " ").take(110)
            )
            detailsCol.addView(TextView(context).apply {
                text = rowText
                setTextColor(if (item.ok) colorMuted else colorWarning)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.MONOSPACE
                fontFeatureSettings = "tnum"
                setPadding(0, dp(2), 0, dp(2))
            })
        }
        val tvToggle = TextView(context).apply {
            text = "▸ $summaryLine"
            setTextColor(colorReasoning)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = "tnum"
            setOnClickListener {
                val expand = detailsCol.visibility != View.VISIBLE
                detailsCol.visibility = if (expand) View.VISIBLE else View.GONE
                text = if (expand) "▾ $summaryLine" else "▸ $summaryLine"
            }
        }
        box.addView(tvToggle)
        box.addView(detailsCol)
        return box
    }

    private fun makeRoundDrawable(fillColor: Int, strokeColor: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(fillColor)
            setStroke(dp(1), strokeColor)
            cornerRadius = dp(radiusDp).toFloat()
        }

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density).toInt()
}
