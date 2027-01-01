package com.example.floatingvolume

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.roundToInt

/**
 * Unified floating AMOLED / Light action banner pill replacing critical toasts
 * across Home, ZArchiver, ADB, Backups, Screenshot, and Sketch with optional
 * Undo, Retry, or View CTAs and >= 48dp accessible hit targets.
 */
object FerriteBannerHost {

    enum class Tone { INFO, SUCCESS, WARNING, ERROR }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var dismissRunnable: Runnable? = null
    private var activeContainer: ViewGroup? = null
    private var activeBannerView: View? = null

    fun show(
        context: Context,
        message: String,
        actionLabel: String? = null,
        tone: Tone = Tone.INFO,
        isDark: Boolean = true,
        durationMs: Long = 4200L,
        onAction: (() -> Unit)? = null
    ) {
        val resolved = unwrapActivity(context)
        if (resolved != null) {
            show(resolved, message, actionLabel, tone, isDark, durationMs, onAction)
            return
        }
        val appCtx = context.applicationContext ?: context
        val toastRun = Runnable {
            Toast.makeText(
                appCtx,
                message,
                if (durationMs > 3000L) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
            ).show()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            toastRun.run()
        } else {
            mainHandler.post(toastRun)
        }
    }

    private fun unwrapActivity(context: Context): Activity? {
        var cur: Context? = context
        var depth = 0
        while (cur is ContextWrapper && depth < 8) {
            if (cur is Activity) return cur
            cur = cur.baseContext
            depth++
        }
        return cur as? Activity
    }

    fun show(
        activity: Activity,
        message: String,
        actionLabel: String? = null,
        tone: Tone = Tone.INFO,
        isDark: Boolean = true,
        durationMs: Long = 4200L,
        onAction: (() -> Unit)? = null
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val runnable = Runnable {
            if (activity.isFinishing || activity.isDestroyed) return@Runnable
            val decor = activity.window?.decorView as? ViewGroup ?: return@Runnable
            dismissInternal()

            fun dp(v: Float): Int =
                (v * activity.resources.displayMetrics.density).roundToInt()

            val accentHex = when (tone) {
                Tone.SUCCESS -> "#10B981"
                Tone.WARNING -> "#F59E0B"
                Tone.ERROR -> "#EF4444"
                Tone.INFO -> if (isDark) "#06B6D4" else "#0891B2"
            }
            val bgHex = if (isDark) "#0E0E12" else "#FFFFFF"
            val textHex = if (isDark) "#F2F2F5" else "#0F172A"

            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14f), dp(8f), dp(10f), dp(8f))
                minimumHeight = dp(48f)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(16f).toFloat()
                    setColor(Color.parseColor(bgHex))
                    setStroke(dp(1.2f).coerceAtLeast(1), Color.parseColor(accentHex))
                }
                elevation = dp(8f).toFloat()
            }

            val dot = View(activity).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor(accentHex))
                }
            }
            row.addView(dot, LinearLayout.LayoutParams(dp(8f), dp(8f)).apply {
                marginEnd = dp(10f)
            })

            val tvMsg = TextView(activity).apply {
                text = message
                setTextColor(Color.parseColor(textHex))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.DEFAULT_BOLD
                maxLines = 2
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }
            row.addView(tvMsg, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            if (!actionLabel.isNullOrBlank() && onAction != null) {
                val btn = TextView(activity).apply {
                    text = actionLabel
                    setTextColor(Color.parseColor(accentHex))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    typeface = Typeface.DEFAULT_BOLD
                    gravity = Gravity.CENTER
                    minimumWidth = dp(48f)
                    minimumHeight = dp(48f)
                    setPadding(dp(12f), dp(6f), dp(12f), dp(6f))
                    setOnClickListener {
                        dismissInternal()
                        onAction.invoke()
                    }
                }
                row.addView(btn, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ))
            }

            val dismissBtn = TextView(activity).apply {
                text = "✕"
                setTextColor(Color.parseColor(if (isDark) "#9CA3AF" else "#64748B"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                gravity = Gravity.CENTER
                minimumWidth = dp(48f)
                minimumHeight = dp(48f)
                setOnClickListener { dismissInternal() }
            }
            row.addView(dismissBtn, LinearLayout.LayoutParams(dp(48f), dp(48f)))

            val lp = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply {
                marginStart = dp(16f)
                marginEnd = dp(16f)
                bottomMargin = dp(82f)
            }
            row.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) {
                    if (activeBannerView === v) dismissInternal()
                }
            })
            decor.addView(row, lp)
            activeContainer = decor
            activeBannerView = row

            val autoHide = Runnable { dismissInternal() }
            dismissRunnable = autoHide
            mainHandler.postDelayed(autoHide, durationMs.coerceIn(1800L, 9000L))
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runnable.run()
        } else {
            mainHandler.post(runnable)
        }
    }

    fun dismiss() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            dismissInternal()
        } else {
            mainHandler.post { dismissInternal() }
        }
    }

    private fun dismissInternal() {
        dismissRunnable?.let { mainHandler.removeCallbacks(it) }
        dismissRunnable = null
        val view = activeBannerView
        val parent = activeContainer
        if (view != null && parent != null) {
            runCatching { parent.removeView(view) }
        }
        activeBannerView = null
        activeContainer = null
    }
}
