package com.example.floatingvolume

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/**
 * Shared bounded daemon thread pools for FERRITE.
 * All pools use allowCoreThreadTimeOut(true) so idle workers release memory automatically.
 */
object FerriteExecutors {
    const val IO_MAX_THREADS = 4
    const val ADB_MAX_THREADS = 4
    const val CRYPTO_MAX_THREADS = 2
    const val VOICE_MIC_MAX_THREADS = 1
    const val VOICE_WORKER_MAX_THREADS = 2
    const val VOICE_DOWNLOAD_MAX_THREADS = 2

    private val ioSeq = AtomicInteger(1)
    private val adbSeq = AtomicInteger(1)
    private val cryptoSeq = AtomicInteger(1)
    private val voiceMicSeq = AtomicInteger(1)
    private val voiceWorkerSeq = AtomicInteger(1)
    private val voiceDownloadSeq = AtomicInteger(1)

    @Volatile private var ioPoolRef: ExecutorService? = null
    @Volatile private var adbPoolRef: ExecutorService? = null
    @Volatile private var cryptoPoolRef: ExecutorService? = null
    @Volatile private var voiceMicPoolRef: ExecutorService? = null
    @Volatile private var voiceWorkerPoolRef: ExecutorService? = null
    @Volatile private var voiceDownloadPoolRef: ExecutorService? = null

    private fun daemonFactory(prefix: String, seq: AtomicInteger): ThreadFactory = ThreadFactory { r ->
        Thread(r, "${prefix}-${seq.getAndIncrement()}").apply {
            isDaemon = true
        }
    }

    private fun newBoundedPool(
        core: Int,
        max: Int,
        queueCap: Int,
        keepAliveSec: Long,
        prefix: String,
        seq: AtomicInteger
    ): ThreadPoolExecutor = ThreadPoolExecutor(
        core,
        max,
        keepAliveSec,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(queueCap),
        daemonFactory(prefix, seq),
        ThreadPoolExecutor.AbortPolicy()
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    val ioPool: ExecutorService
        get() = ioPoolRef?.takeIf { !it.isShutdown && !it.isTerminated } ?: synchronized(this) {
            ioPoolRef?.takeIf { !it.isShutdown && !it.isTerminated }
                ?: newBoundedPool(2, IO_MAX_THREADS, 256, 30L, "ferrite-io", ioSeq).also { ioPoolRef = it }
        }

    val adbPool: ExecutorService
        get() = adbPoolRef?.takeIf { !it.isShutdown && !it.isTerminated } ?: synchronized(this) {
            adbPoolRef?.takeIf { !it.isShutdown && !it.isTerminated }
                ?: newBoundedPool(1, ADB_MAX_THREADS, 128, 30L, "ferrite-adb", adbSeq).also { adbPoolRef = it }
        }

    val cryptoPool: ExecutorService
        get() = cryptoPoolRef?.takeIf { !it.isShutdown && !it.isTerminated } ?: synchronized(this) {
            cryptoPoolRef?.takeIf { !it.isShutdown && !it.isTerminated }
                ?: newBoundedPool(1, CRYPTO_MAX_THREADS, 64, 30L, "ferrite-crypto", cryptoSeq).also { cryptoPoolRef = it }
        }

    /** Dedicated 1-thread mic capture executor (auto-retires after 30s idle). */
    val voiceMicPool: ExecutorService
        get() = voiceMicPoolRef?.takeIf { !it.isShutdown && !it.isTerminated } ?: synchronized(this) {
            voiceMicPoolRef?.takeIf { !it.isShutdown && !it.isTerminated }
                ?: newBoundedPool(1, VOICE_MIC_MAX_THREADS, 4, 30L, "ferrite-voice-mic", voiceMicSeq).also { voiceMicPoolRef = it }
        }

    /** Dedicated 2-thread native ASR worker executor for Slot A + Slot B (auto-retires after 30s idle). */
    val voiceWorkerPool: ExecutorService
        get() = voiceWorkerPoolRef?.takeIf { !it.isShutdown && !it.isTerminated } ?: synchronized(this) {
            voiceWorkerPoolRef?.takeIf { !it.isShutdown && !it.isTerminated }
                ?: newBoundedPool(2, VOICE_WORKER_MAX_THREADS, 8, 30L, "ferrite-voice-asr", voiceWorkerSeq).also { voiceWorkerPoolRef = it }
        }

    /** Dedicated 2-thread voice model download executor (auto-retires after 30s idle). */
    val voiceDownloadPool: ExecutorService
        get() = voiceDownloadPoolRef?.takeIf { !it.isShutdown && !it.isTerminated } ?: synchronized(this) {
            voiceDownloadPoolRef?.takeIf { !it.isShutdown && !it.isTerminated }
                ?: newBoundedPool(2, VOICE_DOWNLOAD_MAX_THREADS, 16, 30L, "ferrite-voice-dl", voiceDownloadSeq).also { voiceDownloadPoolRef = it }
        }

    /** Submits a task to [pool], swallowing [RejectedExecutionException] if shutting down/saturated. */
    fun executeSafe(pool: ExecutorService, task: Runnable): Boolean {
        return try {
            pool.execute(task)
            true
        } catch (_: RejectedExecutionException) {
            false
        } catch (_: Throwable) {
            false
        }
    }

    fun executeIo(task: Runnable): Boolean = executeSafe(ioPool, task)
    fun executeAdb(task: Runnable): Boolean = executeSafe(adbPool, task)
    fun executeCrypto(task: Runnable): Boolean = executeSafe(cryptoPool, task)
    fun executeVoiceMic(task: Runnable): Boolean = executeSafe(voiceMicPool, task)
    fun executeVoiceWorker(task: Runnable): Boolean = executeSafe(voiceWorkerPool, task)
    fun executeVoiceDownload(task: Runnable): Boolean = executeSafe(voiceDownloadPool, task)

    fun shutdownGracefully(pool: ExecutorService?, timeoutMs: Long = 500L) {
        if (pool == null || pool.isShutdown) return
        pool.shutdown()
        try {
            if (!pool.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS)) {
                pool.shutdownNow()
            }
        } catch (_: InterruptedException) {
            pool.shutdownNow()
            Thread.currentThread().interrupt()
        }
    }

    fun shutdownAll(timeoutMs: Long = 500L) {
        val pools: List<ExecutorService?>
        synchronized(this) {
            pools = listOf(ioPoolRef, adbPoolRef, cryptoPoolRef, voiceMicPoolRef, voiceWorkerPoolRef, voiceDownloadPoolRef)
            ioPoolRef = null
            adbPoolRef = null
            cryptoPoolRef = null
            voiceMicPoolRef = null
            voiceWorkerPoolRef = null
            voiceDownloadPoolRef = null
        }
        pools.forEach { shutdownGracefully(it, timeoutMs) }
    }
}

/**
 * Compact API 30+/33+ compatibility helpers for PackageManager flags and IME insets.
 */
object FerritePlatformCompat {
    fun getPackageInfoCompat(pm: PackageManager, packageName: String, flags: Long = 0L): PackageInfo {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(flags))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(packageName, flags.toInt())
        }
    }

    fun getApplicationInfoCompat(pm: PackageManager, packageName: String, flags: Long = 0L): ApplicationInfo {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(flags))
        } else {
            @Suppress("DEPRECATION")
            pm.getApplicationInfo(packageName, flags.toInt())
        }
    }

    fun queryIntentActivitiesCompat(pm: PackageManager, intent: Intent, flags: Long = 0L): List<ResolveInfo> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(flags))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, flags.toInt())
        }
    }

    /**
     * Configures edge-to-edge IME resizing on API 30+ and restricts deprecated
     * SOFT_INPUT_ADJUST_RESIZE strictly to < API 30.
     */
    fun setSoftInputAdjustResizeCompat(window: Window?, alsoStateVisible: Boolean = false) {
        window ?: return
        val visFlag = if (alsoStateVisible) WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE else 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { WindowCompat.setDecorFitsSystemWindows(window, false) }
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING or visFlag)
        } else {
            @Suppress("DEPRECATION")
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or visFlag)
        }
    }

    /** Returns overlay softInputMode flag avoiding deprecated SOFT_INPUT_ADJUST_RESIZE on API 30+. */
    fun overlaySoftInputModeCompat(alsoStateVisible: Boolean = false): Int {
        val visFlag = if (alsoStateVisible) WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE else 0
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING or visFlag
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or visFlag
        }
    }

    /**
     * Applies WindowInsetsCompat.Type.ime() (and systemBars bottom inset) padding to [rootView]
     * on API 30+ while preserving existing horizontal/top padding and [baseBottomPaddingPx].
     */
    fun applyImeBottomInsets(rootView: View, baseBottomPaddingPx: Int = rootView.paddingBottom) {
        val baseLeft = rootView.paddingLeft
        val baseTop = rootView.paddingTop
        val baseRight = rootView.paddingRight
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ViewCompat.setOnApplyWindowInsetsListener(rootView) { view, insets ->
                val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
                val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
                val bottomInset = maxOf(ime.bottom, sys.bottom)
                view.setPadding(baseLeft, baseTop, baseRight, baseBottomPaddingPx + bottomInset)
                insets
            }
            ViewCompat.requestApplyInsets(rootView)
        }
    }
}

/**
 * Shared pure-Kotlin / lightweight Android UI sizing and byte-formatting helpers.
 * Consolidates duplicated dp/dpI/dpF/formatBytes definitions across controllers.
 */
object FerriteUiHelpers {
    fun dpF(context: Context, value: Float): Float =
        value * context.resources.displayMetrics.density

    fun dpI(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).roundToInt()

    fun dp(context: Context, value: Float): Int =
        dpF(context, value).roundToInt()

    /** Pure-JVM human-readable byte formatter (zero Android framework dependency). */
    fun formatBytes(bytes: Long): String {
        val safe = if (bytes < 0L) 0L else bytes
        return when {
            safe < 1024L -> "${safe} B"
            safe < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", safe / 1024.0)
            safe < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f MB", safe / (1024.0 * 1024.0))
            else -> String.format(Locale.US, "%.2f GB", safe / (1024.0 * 1024.0 * 1024.0))
        }
    }
}

/**
 * Unified v6.9 themed dialog builder (zero AlertDialog.Builder, zero Material Components,
 * zero AI/MediaPipe/LiteRT imports for coreRelease safety, zero retained Activity refs).
 *
 * Guarantees on every dialog:
 * - AMOLED (#000000/#0E0E12) and Light (#F8FAFC/#FFFFFF) theme parity
 * - 48dp+ touch targets on every button and list row
 * - !activity.isFinishing && !activity.isDestroyed lifecycle guard
 * - Automatic FLAG_SECURE propagation from AppLockManager.shouldUseFlagSecure()
 * - Live in-place theme repaint via WeakHashMap<Dialog, (Boolean) -> Unit>
 */
object FerriteDialogCompat {
    private val openRepaintHooks = WeakHashMap<Dialog, (Boolean) -> Unit>()

    private fun resolveActivity(context: Context?): Activity? {
        var cur = context
        var depth = 0
        while (cur is ContextWrapper && depth < 12) {
            if (cur is Activity) return cur
            cur = cur.baseContext
            depth++
        }
        return null
    }

    fun canShowDialog(context: Context?): Boolean {
        if (context == null) return false
        val act = resolveActivity(context) ?: return true
        return !act.isFinishing && !act.isDestroyed
    }

    fun applyFlagSecure(dialog: Dialog, context: Context, explicitSecure: Boolean? = null) {
        val secure = explicitSecure ?: runCatching {
            AppLockManager.getInstance(context.applicationContext).shouldUseFlagSecure()
        }.getOrDefault(false)
        dialog.window?.let { win ->
            if (secure) win.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            else win.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    fun registerRepaintHook(dialog: Dialog, hook: (Boolean) -> Unit) {
        synchronized(openRepaintHooks) {
            openRepaintHooks[dialog] = hook
        }
        dialog.setOnDismissListener {
            synchronized(openRepaintHooks) {
                openRepaintHooks.remove(dialog)
            }
        }
    }

    fun repaintOpenDialogs(isDark: Boolean) {
        val hooks: List<(Boolean) -> Unit>
        synchronized(openRepaintHooks) {
            hooks = openRepaintHooks.entries
                .filter { it.key.isShowing }
                .map { it.value }
        }
        hooks.forEach { fn -> runCatching { fn(isDark) } }
    }

    fun resolveDarkTheme(context: Context, explicitDark: Boolean? = null): Boolean {
        if (explicitDark != null) return explicitDark
        return runCatching {
            val prefs = FloatingVolumeService.openCanonicalPrefs(context)
            prefs.getBoolean(FloatingVolumeService.KEY_DARK_THEME, true)
        }.getOrDefault(true)
    }

    fun showDialog(
        context: Context,
        title: CharSequence? = null,
        message: CharSequence? = null,
        customView: View? = null,
        items: Array<CharSequence>? = null,
        onItemClick: ((Int) -> Unit)? = null,
        positiveText: CharSequence? = null,
        positiveDestructive: Boolean = false,
        onPositive: (() -> Unit)? = null,
        negativeText: CharSequence? = null,
        onNegative: (() -> Unit)? = null,
        neutralText: CharSequence? = null,
        onNeutral: (() -> Unit)? = null,
        cancelable: Boolean = true,
        isDark: Boolean? = null,
        onDismissExtra: (() -> Unit)? = null,
        widthFraction: Float = 0.92f
    ): Dialog? {
        if (!canShowDialog(context)) return null
        var dark = resolveDarkTheme(context, isDark)

        val dialog = Dialog(context).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setCancelable(cancelable)
            setCanceledOnTouchOutside(cancelable)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val padH = FerriteUiHelpers.dpI(context, 18)
            val padV = FerriteUiHelpers.dpI(context, 16)
            setPadding(padH, padV, padH, padV)
        }

        val tvTitle = if (!title.isNullOrBlank()) {
            TextView(context).apply {
                text = title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(0, 0, 0, FerriteUiHelpers.dpI(context, 8))
            }.also { card.addView(it) }
        } else null

        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = true
        }
        val bodyContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        val tvMsg = if (!message.isNullOrBlank()) {
            TextView(context).apply {
                text = message
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setLineSpacing(0f, 1.2f)
                setPadding(0, 0, 0, FerriteUiHelpers.dpI(context, 10))
            }.also { bodyContainer.addView(it) }
        } else null

        val itemRows = mutableListOf<TextView>()
        val itemDividers = mutableListOf<View>()
        if (items != null && items.isNotEmpty()) {
            items.forEachIndexed { idx, label ->
                val row = TextView(context).apply {
                    text = label
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                    gravity = Gravity.CENTER_VERTICAL
                    minHeight = FerriteUiHelpers.dpI(context, 48)
                    val pH = FerriteUiHelpers.dpI(context, 12)
                    val pV = FerriteUiHelpers.dpI(context, 10)
                    setPadding(pH, pV, pH, pV)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setOnClickListener {
                        dialog.dismiss()
                        onItemClick?.invoke(idx)
                    }
                }
                itemRows.add(row)
                bodyContainer.addView(
                    row,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                )
                if (idx < items.lastIndex) {
                    val div = View(context)
                    itemDividers.add(div)
                    bodyContainer.addView(
                        div,
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
                    )
                }
            }
        }

        if (customView != null) {
            (customView.parent as? ViewGroup)?.removeView(customView)
            bodyContainer.addView(
                customView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }

        scroll.addView(bodyContainer)
        card.addView(
            scroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(0, FerriteUiHelpers.dpI(context, 12), 0, 0)
        }

        fun makeActionButton(text: CharSequence, onClick: (() -> Unit)?): TextView = TextView(context).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            minHeight = FerriteUiHelpers.dpI(context, 48)
            minWidth = FerriteUiHelpers.dpI(context, 64)
            val pH = FerriteUiHelpers.dpI(context, 14)
            setPadding(pH, 0, pH, 0)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setOnClickListener {
                dialog.dismiss()
                onClick?.invoke()
            }
        }

        val btnNeutral = if (!neutralText.isNullOrBlank()) {
            makeActionButton(neutralText, onNeutral).also {
                btnRow.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                btnRow.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
            }
        } else null

        val btnNegative = if (!negativeText.isNullOrBlank()) {
            makeActionButton(negativeText, onNegative).also {
                btnRow.addView(
                    it,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        marginEnd = FerriteUiHelpers.dpI(context, 8)
                    }
                )
            }
        } else null

        val btnPositive = if (!positiveText.isNullOrBlank()) {
            makeActionButton(positiveText, onPositive).also {
                btnRow.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
        } else null

        if (btnNeutral != null || btnNegative != null || btnPositive != null) {
            card.addView(
                btnRow,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
        }

        val wrapper = FrameLayout(context).apply {
            addView(
                card,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }

        fun paint(darkNow: Boolean) {
            dark = darkNow
            val bgHex = if (darkNow) "#0E0E12" else "#FFFFFF"
            val borderHex = if (darkNow) "#27272A" else "#CBD5E1"
            val titleHex = if (darkNow) "#F8FAFC" else "#0F172A"
            val msgHex = if (darkNow) "#CBD5E1" else "#334155"
            val divHex = if (darkNow) "#1E1E26" else "#E2E8F0"
            val mutedHex = if (darkNow) "#94A3B8" else "#475569"
            val posFillHex = if (positiveDestructive) "#DC2626" else "#2563EB"
            val secFillHex = if (darkNow) "#18181F" else "#F1F5F9"

            card.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = FerriteUiHelpers.dpF(context, 20f)
                setColor(Color.parseColor(bgHex))
                setStroke(FerriteUiHelpers.dpI(context, 1), Color.parseColor(borderHex))
            }
            tvTitle?.setTextColor(Color.parseColor(titleHex))
            tvMsg?.setTextColor(Color.parseColor(msgHex))
            itemRows.forEach { it.setTextColor(Color.parseColor(titleHex)) }
            itemDividers.forEach { it.setBackgroundColor(Color.parseColor(divHex)) }
            btnNeutral?.setTextColor(Color.parseColor(mutedHex))
            btnNegative?.apply {
                setTextColor(Color.parseColor(titleHex))
                background = GradientDrawable().apply {
                    cornerRadius = FerriteUiHelpers.dpF(context, 12f)
                    setColor(Color.parseColor(secFillHex))
                }
            }
            btnPositive?.apply {
                setTextColor(Color.WHITE)
                background = GradientDrawable().apply {
                    cornerRadius = FerriteUiHelpers.dpF(context, 12f)
                    setColor(Color.parseColor(posFillHex))
                }
            }
        }

        paint(dark)
        dialog.setContentView(wrapper)
        applyFlagSecure(dialog, context)
        FerritePlatformCompat.setSoftInputAdjustResizeCompat(dialog.window)
        FerritePlatformCompat.applyImeBottomInsets(card)

        val maxW = (context.resources.displayMetrics.widthPixels * widthFraction.coerceIn(0.7f, 0.96f)).roundToInt()
        val maxH = (context.resources.displayMetrics.heightPixels * 0.84f).roundToInt()
        dialog.window?.setLayout(maxW, ViewGroup.LayoutParams.WRAP_CONTENT)
        card.post {
            if (card.height > maxH && dialog.isShowing) {
                (scroll.layoutParams as? LinearLayout.LayoutParams)?.apply {
                    height = 0
                    weight = 1f
                }
                scroll.requestLayout()
                dialog.window?.setLayout(maxW, maxH)
            }
        }

        synchronized(openRepaintHooks) {
            openRepaintHooks[dialog] = { nextDark -> paint(nextDark) }
        }
        dialog.setOnDismissListener {
            synchronized(openRepaintHooks) {
                openRepaintHooks.remove(dialog)
            }
            onDismissExtra?.invoke()
        }

        runCatching { dialog.show() }
        return dialog
    }

    fun showSingleChoiceDialog(
        context: Context,
        title: CharSequence,
        options: Array<CharSequence>,
        selectedIndex: Int,
        onSelected: (Int) -> Unit,
        negativeText: CharSequence? = "Cancel",
        isDark: Boolean? = null
    ): Dialog? {
        if (!canShowDialog(context)) return null
        val dark = resolveDarkTheme(context, isDark)
        val container = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        var dlgRef: Dialog? = null
        options.forEachIndexed { idx, label ->
            val selected = idx == selectedIndex
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = FerriteUiHelpers.dpI(context, 48)
                val pH = FerriteUiHelpers.dpI(context, 12)
                val pV = FerriteUiHelpers.dpI(context, 10)
                setPadding(pH, pV, pH, pV)
                background = GradientDrawable().apply {
                    cornerRadius = FerriteUiHelpers.dpF(context, 12f)
                    if (selected) {
                        setColor(Color.parseColor(if (dark) "#172554" else "#DBEAFE"))
                        setStroke(FerriteUiHelpers.dpI(context, 1), Color.parseColor("#3B82F6"))
                    } else {
                        setColor(Color.TRANSPARENT)
                    }
                }
                setOnClickListener {
                    dlgRef?.dismiss()
                    onSelected(idx)
                }
            }
            val dotSize = FerriteUiHelpers.dpI(context, 16)
            val dot = View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(if (selected) Color.parseColor("#3B82F6") else Color.TRANSPARENT)
                    setStroke(
                        FerriteUiHelpers.dpI(context, 2),
                        Color.parseColor(if (selected) "#60A5FA" else if (dark) "#64748B" else "#94A3B8")
                    )
                }
            }
            val tv = TextView(context).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                setTextColor(Color.parseColor(if (dark) "#F8FAFC" else "#0F172A"))
                if (selected) setTypeface(typeface, Typeface.BOLD)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            row.addView(dot, LinearLayout.LayoutParams(dotSize, dotSize).apply {
                marginEnd = FerriteUiHelpers.dpI(context, 12)
            })
            row.addView(tv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            container.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = FerriteUiHelpers.dpI(context, 4)
            })
        }
        dlgRef = showDialog(
            context = context,
            title = title,
            customView = container,
            negativeText = negativeText,
            isDark = dark
        )
        return dlgRef
    }

    fun showMultiChoiceDialog(
        context: Context,
        title: CharSequence,
        options: Array<CharSequence>,
        initialChecked: BooleanArray,
        positiveText: CharSequence = "Save",
        negativeText: CharSequence? = "Cancel",
        isDark: Boolean? = null,
        onSave: (BooleanArray) -> Unit
    ): Dialog? {
        if (!canShowDialog(context)) return null
        val dark = resolveDarkTheme(context, isDark)
        val state = initialChecked.copyOf()
        val container = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        fun paintRow(row: LinearLayout, box: View, tv: TextView, checked: Boolean) {
            row.background = GradientDrawable().apply {
                cornerRadius = FerriteUiHelpers.dpF(context, 12f)
                if (checked) {
                    setColor(Color.parseColor(if (dark) "#172554" else "#DBEAFE"))
                    setStroke(FerriteUiHelpers.dpI(context, 1), Color.parseColor("#3B82F6"))
                } else {
                    setColor(Color.TRANSPARENT)
                }
            }
            box.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = FerriteUiHelpers.dpF(context, 5f)
                setColor(if (checked) Color.parseColor("#2563EB") else Color.TRANSPARENT)
                setStroke(
                    FerriteUiHelpers.dpI(context, 2),
                    Color.parseColor(if (checked) "#60A5FA" else if (dark) "#64748B" else "#94A3B8")
                )
            }
            tv.setTextColor(Color.parseColor(if (dark) "#F8FAFC" else "#0F172A"))
            tv.setTypeface(null, if (checked) Typeface.BOLD else Typeface.NORMAL)
        }

        options.forEachIndexed { idx, label ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = FerriteUiHelpers.dpI(context, 48)
                val pH = FerriteUiHelpers.dpI(context, 12)
                val pV = FerriteUiHelpers.dpI(context, 10)
                setPadding(pH, pV, pH, pV)
            }
            val boxSize = FerriteUiHelpers.dpI(context, 18)
            val box = View(context)
            val tv = TextView(context).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            paintRow(row, box, tv, state.getOrElse(idx) { false })
            row.setOnClickListener {
                if (idx < state.size) {
                    state[idx] = !state[idx]
                    paintRow(row, box, tv, state[idx])
                }
            }
            row.addView(box, LinearLayout.LayoutParams(boxSize, boxSize).apply {
                marginEnd = FerriteUiHelpers.dpI(context, 12)
            })
            row.addView(tv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            container.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = FerriteUiHelpers.dpI(context, 4)
            })
        }

        return showDialog(
            context = context,
            title = title,
            customView = container,
            positiveText = positiveText,
            onPositive = { onSave(state.copyOf()) },
            negativeText = negativeText,
            isDark = dark
        )
    }
}
