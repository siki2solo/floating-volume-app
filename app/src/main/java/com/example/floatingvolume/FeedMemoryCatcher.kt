package com.example.floatingvolume

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * "Feed the Slime" Memory Catcher.
 *
 * After saving a Smart Screenshot or Clipboard Vault clip, displays a single tracked,
 * non-intrusive 5-second floating "Feed to RAG" pill (reusing one overlay instance with
 * isAttachedToWindow guards, onConfigurationChanged re-clamping, and onDestroy() cleanup).
 *
 * Tapping "Feed to RAG" indexes the clip/image via EmbeddingGemmaEngineImpl / AsmChatRagStore,
 * awards Slime Evolution XP, and notifies the Slime Orb via a thread-safe in-process
 * CopyOnWriteArrayList listener bus to trigger EATING_MEMORY -> HAPPY.
 */
object FeedMemoryCatcher {

    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "FeedMemoryRagIo").apply { isDaemon = true }
    }

    private var activePillView: View? = null
    private var activePillParams: WindowManager.LayoutParams? = null
    private var activeWindowManager: WindowManager? = null
    private var autoDismissRunnable: Runnable? = null

    fun registerSlimeFeedListener(listener: (String) -> Unit) {
        if (!listeners.contains(listener)) {
            listeners.add(listener)
        }
    }

    fun unregisterSlimeFeedListener(listener: (String) -> Unit) {
        listeners.remove(listener)
    }

    fun offerTextFeed(context: Context, title: String, content: String) {
        if (AppLockManager.isDuressSessionActive()) return
        val clean = content.trim()
        if (clean.length < 4) return
        val appCtx = context.applicationContext
        mainHandler.post {
            showFeedPill(
                context = appCtx,
                pillLabel = "Feed to RAG",
                onFeedTapped = {
                    ingestTextAndNotify(appCtx, title.ifBlank { "Clipboard Clip" }, clean)
                }
            )
        }
    }

    fun offerScreenshotFeed(context: Context, imageFile: File, ocrHint: String = "") {
        if (AppLockManager.isDuressSessionActive()) return
        if (!imageFile.exists() || imageFile.length() < 64L) return
        val appCtx = context.applicationContext
        mainHandler.post {
            showFeedPill(
                context = appCtx,
                pillLabel = "Feed Shot to RAG",
                onFeedTapped = {
                    ingestScreenshotAndNotify(appCtx, imageFile, ocrHint)
                }
            )
        }
    }

    fun ingestTextAndNotify(context: Context, title: String, text: String) {
        if (AppLockManager.isDuressSessionActive()) return
        val appCtx = context.applicationContext
        ioExecutor.execute {
            if (AppLockManager.isDuressSessionActive()) return@execute
            val orch = AsmModelOrchestrator.getInstance(appCtx)
            val store = AsmChatRagStore(appCtx)
            val ingestRes = store.ingestTextDocumentWithStatus(
                title = title,
                fullText = text,
                embedFn = { chunk -> orch.embedTextForRag(chunk) }
            )
            val unlocked = if (!ingestRes.isDuplicate) {
                SlimeEvolutionManager(appCtx).recordInteractionXp(2)
            } else null
            mainHandler.post {
                if (ingestRes.isDuplicate) {
                    Toast.makeText(appCtx, "Already saved in Slime RAG (deduplicated)", Toast.LENGTH_SHORT).show()
                } else {
                    notifySlimeFed(title)
                    val msg = if (unlocked != null) {
                        "Fed to Slime RAG! Evolved: ${unlocked.shortLabel}"
                    } else {
                        "Fed to Slime RAG (+2 XP)"
                    }
                    Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    fun ingestScreenshotAndNotify(context: Context, imageFile: File, ocrHint: String) {
        if (AppLockManager.isDuressSessionActive()) return
        val appCtx = context.applicationContext
        ioExecutor.execute {
            if (AppLockManager.isDuressSessionActive()) return@execute
            val orch = AsmModelOrchestrator.getInstance(appCtx)
            val store = AsmChatRagStore(appCtx)
            val bmp = runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(imageFile.absolutePath, bounds)
                var sample = 1
                while (bounds.outWidth / (sample * 2) >= 1024 || bounds.outHeight / (sample * 2) >= 1024) sample *= 2
                BitmapFactory.decodeFile(
                    imageFile.absolutePath,
                    BitmapFactory.Options().apply { inSampleSize = sample }
                )
            }.getOrNull()
            val vec = if (bmp != null) {
                try {
                    orch.embedImageForRag(bmp)
                } finally {
                    if (!bmp.isRecycled) runCatching { bmp.recycle() }
                }
            } else null

            val caption = ocrHint.ifBlank { "Smart Screenshot (${imageFile.name})" }
            val textVec = vec ?: orch.embedTextForRag(caption)
            val ingestRes = store.ingestImageDocumentWithStatus(
                title = "Smart Shot",
                captionOrOcr = caption,
                imageEmbedding = textVec,
                imageFile = imageFile
            )
            val unlocked = if (!ingestRes.isDuplicate) {
                SlimeEvolutionManager(appCtx).recordInteractionXp(2)
            } else null
            mainHandler.post {
                if (ingestRes.isDuplicate) {
                    Toast.makeText(appCtx, "Screenshot already in Slime RAG (deduplicated)", Toast.LENGTH_SHORT).show()
                } else {
                    notifySlimeFed("Smart Shot")
                    val msg = if (unlocked != null) {
                        "Shot fed to Slime RAG! Evolved: ${unlocked.shortLabel}"
                    } else {
                        "Smart Shot fed to Slime RAG (+2 XP)"
                    }
                    Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun notifySlimeFed(label: String) {
        listeners.forEach { l -> runCatching { l(label) } }
    }

    private fun showFeedPill(context: Context, pillLabel: String, onFeedTapped: () -> Unit) {
        if (!Settings.canDrawOverlays(context)) return
        dismissActivePill()

        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        val pill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(24).toFloat()
                setColor(Color.parseColor("#F00E0E12"))
                setStroke(dp(1), Color.parseColor("#10B981"))
            }
            elevation = dp(8).toFloat()
        }

        val tvIcon = TextView(context).apply {
            text = "✦"
            setTextColor(Color.parseColor("#10B981"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, 0, dp(6), 0)
        }
        val tvAction = TextView(context).apply {
            text = pillLabel
            setTextColor(Color.parseColor("#F2F2F5"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val tvDismiss = TextView(context).apply {
            text = "✕"
            setTextColor(Color.parseColor("#9CA3AF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(10), dp(4), dp(2), dp(4))
            setOnClickListener { dismissActivePill() }
        }

        pill.addView(tvIcon)
        pill.addView(tvAction)
        pill.addView(tvDismiss)
        pill.setOnClickListener {
            dismissActivePill()
            onFeedTapped()
        }

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val dm = context.resources.displayMetrics
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(88).coerceAtMost((dm.heightPixels * 0.25f).toInt())
        }

        runCatching {
            wm.addView(pill, params)
            activePillView = pill
            activePillParams = params
            activeWindowManager = wm
            val dismiss = Runnable { dismissActivePill() }
            autoDismissRunnable = dismiss
            mainHandler.postDelayed(dismiss, 5_000L)
        }
    }

    fun onConfigurationChanged(context: Context) {
        val view = activePillView ?: return
        val params = activePillParams ?: return
        val wm = activeWindowManager ?: return
        if (!view.isAttachedToWindow) return
        val dm = context.resources.displayMetrics
        val density = dm.density
        params.y = ((88 * density).toInt()).coerceAtMost((dm.heightPixels * 0.25f).toInt())
        runCatching { wm.updateViewLayout(view, params) }
    }

    fun dismissActivePill() {
        autoDismissRunnable?.let { mainHandler.removeCallbacks(it) }
        autoDismissRunnable = null
        val view = activePillView
        val wm = activeWindowManager
        activePillView = null
        activePillParams = null
        activeWindowManager = null
        if (view != null && wm != null && view.isAttachedToWindow) {
            runCatching { wm.removeViewImmediate(view) }
        }
    }

    fun destroy() {
        mainHandler.post { dismissActivePill() }
    }
}
