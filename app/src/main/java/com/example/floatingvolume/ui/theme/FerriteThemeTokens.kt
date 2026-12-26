package com.example.floatingvolume.ui.theme

import android.app.ActivityManager
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.os.PowerManager
import android.view.Window
import androidx.core.content.ContextCompat

/**
 * Single source of truth for Ferrite's dark-only glassy neon blue/purple identity.
 * Uses zero-cost faux-glass (translucent slate + 1dp gradient rim stroke) everywhere
 * and reserves real API 31+ window blur strictly for modal sheets / volume overlay.
 */
object FerriteThemeTokens {

    // 60% — Deep Obsidian Base (never glowing)
    val BG_CANVAS = Color.parseColor("#05060B")        // Main screen background
    val BG_AMOLED = Color.parseColor("#000000")        // Optional pure-black mode
    val BG_NAV_BAR = Color.parseColor("#E6070912")     // Floating bottom nav bar (90%)

    // 30% — Faux-Glass Surfaces (readable in sunlight, 60 FPS on budget phones)
    val SURFACE_GLASS_CARD = Color.parseColor("#CC111625")   // 80% translucent slate
    val SURFACE_READING = Color.parseColor("#EE0E1320")      // 93% dense lists (Chat / Files / Logs)
    val SURFACE_ELEVATED = Color.parseColor("#E6161D31")     // Sheets, dialogs, menus
    val SURFACE_INSET = Color.parseColor("#FF0A0E18")        // Inputs, code blocks, slider tracks

    // Glass Rim Borders (layered directional highlight = frosted glass look without blur)
    val STROKE_BLUE_RIM = Color.parseColor("#4238BDF8")      // Electric blue 26%
    val STROKE_PURPLE_RIM = Color.parseColor("#33A855F7")    // Neon purple 20%
    val STROKE_SUBTLE = Color.parseColor("#18FFFFFF")        // Crisp hairline 9%
    val STROKE_DIVIDER = Color.parseColor("#14A5B4CF")       // Soft divider

    // 10% — Earned Neon Accents (blue = control/state, purple = AI/creative)
    val ACCENT_BLUE = Color.parseColor("#38BDF8")            // Primary actions, toggles, links
    val ACCENT_CYAN = Color.parseColor("#22D3EE")            // Live ON indicators, telemetry
    val ACCENT_PURPLE = Color.parseColor("#A855F7")          // AI Studio, Sketch, Pro tags
    val ACCENT_VIOLET = Color.parseColor("#8B5CF6")          // Gradient tail / focused rim

    // Soft Glow Halos (strictly 1-2 hero elements per screen — never every card)
    val GLOW_BLUE = Color.parseColor("#2E38BDF8")            // 18%
    val GLOW_PURPLE = Color.parseColor("#2E8B5CF6")          // 18%
    val GLOW_CYAN_ACTIVE = Color.parseColor("#2622D3EE")     // 15%

    // Semantic Status (never rely on blue vs purple alone)
    val STATUS_SUCCESS = Color.parseColor("#10B981")         // Emerald
    val STATUS_WARNING = Color.parseColor("#F59E0B")         // Amber
    val STATUS_ERROR = Color.parseColor("#EF4444")           // Crimson

    // High-Contrast Text Hierarchy (sunlight-safe WCAG AA+ over #05060B / #111625)
    val TEXT_PRIMARY = Color.parseColor("#F1F5FF")           // ~15:1 contrast
    val TEXT_SECONDARY = Color.parseColor("#A5B4CF")         // ~7.5:1 contrast
    val TEXT_TERTIARY = Color.parseColor("#6E7D9B")          // ~4.5:1 metadata/hints
    val TEXT_ON_ACCENT = Color.parseColor("#040914")         // Ink text on bright cyan/blue pills

    // Corner Radii (dp)
    const val RADIUS_CARD_DP = 20f
    const val RADIUS_INNER_DP = 14f
    const val RADIUS_PILL_DP = 999f

    fun glassCardDrawable(
        density: Float,
        radiusDp: Float = RADIUS_CARD_DP,
        denseForReading: Boolean = false,
        purpleBias: Boolean = false
    ): Drawable {
        val fill = if (denseForReading) SURFACE_READING else SURFACE_GLASS_CARD
        val rimStart = if (purpleBias) STROKE_PURPLE_RIM else STROKE_BLUE_RIM
        val rimEnd = if (purpleBias) STROKE_BLUE_RIM else STROKE_PURPLE_RIM
        val strokePx = (1f * density).coerceAtLeast(1f).toInt()
        val r = radiusDp * density

        val outerRim = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(rimStart, STROKE_SUBTLE, rimEnd)
        ).apply {
            cornerRadius = r
        }
        val innerFill = GradientDrawable().apply {
            setColor(fill)
            cornerRadius = (r - strokePx).coerceAtLeast(0f)
        }
        return LayerDrawable(arrayOf(outerRim, innerFill)).apply {
            setLayerInset(1, strokePx, strokePx, strokePx, strokePx)
        }
    }

    fun glassPillDrawable(
        density: Float,
        active: Boolean,
        accent: Int = ACCENT_BLUE
    ): GradientDrawable {
        val strokePx = (1f * density).coerceAtLeast(1f).toInt()
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = RADIUS_PILL_DP * density
            if (active) {
                setColor(Color.argb(46, Color.red(accent), Color.green(accent), Color.blue(accent)))
                setStroke(strokePx, Color.argb(180, Color.red(accent), Color.green(accent), Color.blue(accent)))
            } else {
                setColor(Color.parseColor("#1AFFFFFF"))
                setStroke(strokePx, STROKE_SUBTLE)
            }
        }
    }

    /** Optional API 31+ real blur strictly for floating sheets & volume overlay; auto-disables on low-RAM / battery saver. */
    fun canUseHardwareBlur(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        val pm = ContextCompat.getSystemService(context, PowerManager::class.java)
        if (pm?.isPowerSaveMode == true) return false
        val am = ContextCompat.getSystemService(context, ActivityManager::class.java)
        if (am?.isLowRamDevice == true) return false
        return true
    }

    fun applyModalBlurIfSupported(context: Context, window: Window?, radiusPx: Int = 36) {
        if (window == null || !canUseHardwareBlur(context)) return
        runCatching { window.setBackgroundBlurRadius(radiusPx) }
    }
}
