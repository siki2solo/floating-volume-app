package com.example.floatingvolume

import android.os.Handler
import android.os.Looper
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Resolves the active foreground app package into context-aware quick chips
 * and runs capped, noise-filtered Accessibility tree scans OFF the main thread
 * (max depth = 16, max visible nodes = 120, stripping com.android.systemui & status bar chrome).
 */
object ForegroundContextResolver {

    enum class AppCategory(val label: String) {
        VIDEO("Video"),
        BROWSER_DOCS("Browser & Docs"),
        CHAT("Chat"),
        DEFAULT("General")
    }

    data class QuickChipSpec(
        val id: String,
        val label: String,
        val actionKind: String,
        val prompt: String = ""
    )

    data class ResolvedContext(
        val packageName: String,
        val category: AppCategory,
        val chips: List<QuickChipSpec>
    )

    private val scanExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "A11yContextScan").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    private val videoKeywords = listOf(
        "youtube", "netflix", "vlc", "twitch", "primevideo", "avod", "disney",
        "hulu", "mxplayer", "mpv", "tiktok", "musically", "bilibili", "plex", "jellyfin"
    )
    private val browserDocKeywords = listOf(
        "chrome", "firefox", "mozilla", "brave", "emmx", "opera", "vivaldi", "kiwibrowser",
        "duckduckgo", "samsung.android.app.sbrowser", "docs", "drive", "pdf", "reader",
        "notion", "obsidian", "kindle", "word", "office", "wikipedia"
    )
    private val chatKeywords = listOf(
        "whatsapp", "telegram", "discord", "messaging", "mms", "slack", "signal",
        "messenger", "orca", "viber", "line", "wechat", "kakaotalk", "teams", "instagram"
    )

    private val imeKeywords = listOf(
        "inputmethod", "gboard", "honeyboard", "swiftkey", "keyboard", "latinime",
        "florisboard", "openboard", "anysoftkeyboard", "sogou.input", "baidu.input",
        "touchtype", "com.sec.android.inputmethod", ".ime"
    )
    private val launcherKeywords = listOf(
        "launcher", "trebuchet", "nexuslauncher", "miui.home", "sec.android.app.launcher",
        "oneplus.launcher", "lawnchair", "niagara", "teslacoilsw", "smartlauncher",
        "pixel.launcher", "huawei.android.launcher", "oppo.launcher", "bbk.launcher"
    )

    fun isIgnoredPackage(packageName: String, ownPackageName: String = ""): Boolean {
        val clean = packageName.trim()
        if (clean.isBlank()) return true
        if (clean == ownPackageName || clean == "com.android.systemui" || clean == "android") return true
        val lower = clean.lowercase(Locale.US)
        if (imeKeywords.any { lower.contains(it) }) return true
        if (launcherKeywords.any { lower.contains(it) }) return true
        return false
    }

    fun resolveForCurrentForeground(ownPackageName: String): ResolvedContext {
        if (!FloatingAccessibilityService.isConnected()) {
            return ResolvedContext("", AppCategory.DEFAULT, chipsForCategory(AppCategory.DEFAULT))
        }
        val rawPkg = runCatching { FloatingAccessibilityService.getForegroundPackageName(ownPackageName) }
            .getOrDefault("")
            .trim()
        val pkg = if (isIgnoredPackage(rawPkg, ownPackageName)) "" else rawPkg
        val category = classifyPackage(pkg)
        return ResolvedContext(pkg, category, chipsForCategory(category))
    }

    fun classifyPackage(packageName: String): AppCategory {
        if (isIgnoredPackage(packageName)) return AppCategory.DEFAULT
        val lower = packageName.lowercase(Locale.US)
        if (videoKeywords.any { lower.contains(it) }) return AppCategory.VIDEO
        if (browserDocKeywords.any { lower.contains(it) }) return AppCategory.BROWSER_DOCS
        if (chatKeywords.any { lower.contains(it) }) return AppCategory.CHAT
        return AppCategory.DEFAULT
    }

    fun chipsForCategory(category: AppCategory): List<QuickChipSpec> {
        return when (category) {
            AppCategory.VIDEO -> listOf(
                QuickChipSpec("video_sleep", "Sleep Timer", "tier0", "sleep timer 20m"),
                QuickChipSpec("video_dim", "Extra Dim", "tier0", "extra dim on"),
                QuickChipSpec("video_sum", "Summarize", "screen_prompt", "Summarize the key points visible on this video screen.")
            )
            AppCategory.BROWSER_DOCS -> listOf(
                QuickChipSpec("doc_tldr", "TL;DR Screen", "screen_prompt", "Give a crisp 3-bullet TL;DR of the main content on this page."),
                QuickChipSpec("doc_rag", "Save to RAG", "save_rag", ""),
                QuickChipSpec("doc_explain", "Explain", "screen_prompt", "Explain the main topic on this screen in simple terms.")
            )
            AppCategory.CHAT -> listOf(
                QuickChipSpec("chat_reply", "Quick Reply", "screen_prompt", "Draft 2 short natural reply options for the latest message on screen."),
                QuickChipSpec("chat_translate", "Translate", "screen_prompt", "Translate the visible conversation messages into clear English."),
                QuickChipSpec("chat_rewrite", "Rewrite", "screen_prompt", "Polish and clarify the draft reply visible on screen.")
            )
            AppCategory.DEFAULT -> listOf(
                QuickChipSpec("def_circle", "Circle & Explain", "circle_search", ""),
                QuickChipSpec("def_ocr", "Extract Text", "screen_ocr", ""),
                QuickChipSpec("def_ask", "Ask AI", "focus_input", "")
            )
        }
    }

    /**
     * Collects noise-filtered Accessibility text OFF the main thread
     * with strict depth <= 16 and visible node <= 120 caps.
     */
    fun collectFilteredScreenTextAsync(
        ownPackageName: String,
        maxDepth: Int = 16,
        maxNodes: Int = 120,
        onResult: (List<String>) -> Unit
    ) {
        scanExecutor.execute {
            val lines = runCatching {
                FloatingAccessibilityService.collectFilteredScreenSummary(
                    ignorePackage = ownPackageName,
                    maxDepth = maxDepth.coerceIn(4, 16),
                    maxNodes = maxNodes.coerceIn(16, 120)
                )
            }.getOrDefault(emptyList())
            mainHandler.post { onResult(lines) }
        }
    }
}
