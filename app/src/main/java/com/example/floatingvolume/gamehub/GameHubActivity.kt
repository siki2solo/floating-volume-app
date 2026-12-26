package com.example.floatingvolume.gamehub

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONArray
import org.json.JSONObject
import com.example.floatingvolume.AppLockManager
import com.example.floatingvolume.FloatingVolumeService
import kotlin.math.roundToInt

/**
 * Self-contained Ferrite Game Hub Activity (Phase 1):
 *  - Gaming Preset Quick Toggle (saves/restores previous preset ID via canonical prefs)
 *  - Floating Crosshair configuration & overlay launcher
 *  - Touch-Lock launcher with OLED-black dim option
 *  - Screen & Touch Test (multi-touch tracer, Hz/refresh, dead-pixel color cycler)
 *  - 2048 Canvas game (auto-save/resume, 1-step undo, API 29+ 200dp gesture exclusion)
 *  - Reaction Trainer (monotonic timing, false-start guard, last-5 rolling avg)
 */
class GameHubActivity : AppCompatActivity() {

    private var darkMode = true
    private var activeTab = 0
    private var duressDecoy = false
    private var screenOffRegistered = false
    private var finishingToMain = false

    private lateinit var rootLayout: LinearLayout
    private lateinit var contentHost: FrameLayout
    private lateinit var tabButtons: List<LinearLayout>
    private lateinit var tabLabels: List<TextView>
    private lateinit var tabIcons: List<ImageView>
    private lateinit var modeBadgeText: TextView

    private var touchTestView: TouchTestView? = null
    private var game2048View: Game2048View? = null
    private var reactionView: ReactionGameView? = null
  private var snakeView: SnakeGameView? = null
    private var marbleView: MarbleDropView? = null
    private var brickBreakerView: BrickBreakerView? = null
    private var reactionDuelView: ReactionDuelView? = null

    private var utilitiesStatusRefresh: (() -> Unit)? = null

    private val overlayStateListener: () -> Unit = {
        runOnUiThread { utilitiesStatusRefresh?.invoke() }
    }

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                clearReturnToken()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val canonicalPrefs = FloatingVolumeService.openCanonicalPrefs(this)
        darkMode = canonicalPrefs.getBoolean(FloatingVolumeService.KEY_DARK_THEME, true)
        duressDecoy = AppLockManager.isDuressSessionActive()

        applySecureFlagIfRequired()
        applySystemBarAppearance()

        rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(bgScreenHex()))
        }

        rootLayout.addView(buildHeader())
        rootLayout.addView(buildDivider())
        rootLayout.addView(buildTabBar())
        rootLayout.addView(buildDivider())

        contentHost = FrameLayout(this)
        rootLayout.addView(
            contentHost,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        setContentView(rootLayout)
        registerScreenOffReceiver()
        CrosshairOverlayController.addStateListener(overlayStateListener)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (activeTab == 1 && touchTestView?.isDeadPixelMode() == true) {
                    touchTestView?.setDeadPixelMode(false)
                    return
                }
                exitCleanlyToMain()
            }
        })

        val initialTab = intent.getIntExtra(EXTRA_INITIAL_TAB, 0).coerceIn(0, 6)
        selectTab(initialTab)
    }

    override fun onResume() {
        super.onResume()
        val latestDark = FloatingVolumeService.openCanonicalPrefs(this)
            .getBoolean(FloatingVolumeService.KEY_DARK_THEME, true)
        if (latestDark != darkMode) {
            darkMode = latestDark
            applySystemBarAppearance()
            rootLayout.setBackgroundColor(Color.parseColor(bgScreenHex()))
            selectTab(activeTab)
        }
        duressDecoy = AppLockManager.isDuressSessionActive()
        applySecureFlagIfRequired()
        utilitiesStatusRefresh?.invoke()
        if (activeTab == 4) snakeView?.resume()
        if (activeTab == 5) marbleView?.resume()
        if (activeTab == 6) brickBreakerView?.resume()
    }

    override fun onPause() {
        super.onPause()
        game2048View?.saveNow()
        reactionView?.pause()
        snakeView?.pause()
        marbleView?.pause()
        brickBreakerView?.pause()
        GameSynthAudio.releaseAll()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) {
            reactionView?.pause()
            snakeView?.pause()
            marbleView?.pause()
            brickBreakerView?.pause()
        } else {
            if (activeTab == 4) snakeView?.resume()
            if (activeTab == 5) marbleView?.resume()
            if (activeTab == 6) brickBreakerView?.resume()
        }
    }

    override fun onStop() {
        super.onStop()
        // Never leave the self-lock bypass token open if the user pressed Home or switched apps.
        if (!isFinishing || !finishingToMain) {
            clearReturnToken()
        }
    }

    override fun onDestroy() {
        CrosshairOverlayController.removeStateListener(overlayStateListener)
        unregisterScreenOffReceiver()
        touchTestView?.release()
        game2048View?.release()
        reactionView?.release()
        snakeView?.release()
        marbleView?.release()
        brickBreakerView?.release()
        reactionDuelView?.release()
        GameSynthAudio.releaseAll()
        touchTestView = null
        game2048View = null
        reactionView = null
        snakeView = null
        marbleView = null
        brickBreakerView = null
        reactionDuelView = null
        super.onDestroy()
    }

    private fun exitCleanlyToMain() {
        if (!duressDecoy) {
            finishingToMain = true
            stampReturnToken()
        } else {
            finishingToMain = false
            clearReturnToken()
        }
        finish()
    }

    private fun applySecureFlagIfRequired() {
        val useSecure = runCatching { AppLockManager.getInstance(this).shouldUseFlagSecure() }.getOrDefault(false)
        if (useSecure) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    private fun applySystemBarAppearance() {
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.parseColor(bgScreenHex())
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.parseColor(bgScreenHex())
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.isAppearanceLightStatusBars = !darkMode
        controller.isAppearanceLightNavigationBars = !darkMode
    }

    private fun toggleImmersiveBars(immersive: Boolean) {
        WindowCompat.setDecorFitsSystemWindows(window, !immersive)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        if (immersive) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun buildHeader(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(10), dp(6))
            minimumHeight = dp(56)
        }

        val backBtn = FrameLayout(this).apply {
            isClickable = true
            isFocusable = true
            contentDescription = "Back to Ferrite"
            background = pillDrawable(
                if (darkMode) "#0E0E12" else "#FFFFFF",
                strokeHex(),
                12f
            )
            setOnClickListener { exitCleanlyToMain() }
        }
        backBtn.addView(
            ImageView(this).apply {
                setImageDrawable(GameHubIcons.create(GameHubIcons.Kind.BACK, Color.parseColor(textPrimaryHex())))
                scaleType = ImageView.ScaleType.FIT_CENTER
            },
            FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER)
        )
        row.addView(backBtn, LinearLayout.LayoutParams(dp(48), dp(48)))

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, dp(6), 0)
        }
        titleCol.addView(
            TextView(this).apply {
                text = "Ferrite Game Hub"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setTextColor(Color.parseColor(textPrimaryHex()))
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                maxLines = 1
            }
        )
        titleCol.addView(
            TextView(this).apply {
                text = if (duressDecoy) "Utility mode" else "Overlays · Screen Test · Arcade"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(Color.parseColor(textSecondaryHex()))
                maxLines = 1
            }
        )
        row.addView(titleCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        // SFX Mute Toggle (44x48 touch target)
        val sfxBtn = FrameLayout(this).apply {
            isClickable = true
            isFocusable = true
            contentDescription = "Toggle game sound effects"
        }
        val sfxIcon = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        sfxBtn.addView(sfxIcon, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
        fun paintSfxBtn() {
            val on = GameSynthAudio.isSfxEnabled(this)
            sfxBtn.background = pillDrawable(
                if (on) (if (darkMode) "#071B24" else "#ECFEFF") else (if (darkMode) "#0E0E12" else "#FFFFFF"),
                if (on) "#06B6D4" else strokeHex(),
                10f
            )
            sfxIcon.setImageDrawable(
                GameHubIcons.create(
                    if (on) GameHubIcons.Kind.SFX_ON else GameHubIcons.Kind.SFX_OFF,
                    Color.parseColor(if (on) "#06B6D4" else textSecondaryHex())
                )
            )
        }
        paintSfxBtn()
        sfxBtn.setOnClickListener {
            val next = !GameSynthAudio.isSfxEnabled(this)
            GameSynthAudio.setSfxEnabled(this, next)
            paintSfxBtn()
            if (next) GameSynthAudio.play(this, GameSynthAudio.SoundEvent.CountdownGo)
        }
        row.addView(sfxBtn, LinearLayout.LayoutParams(dp(44), dp(48)).apply { marginEnd = dp(4) })

        // Haptics Toggle (44x48 touch target)
        val hapticsBtn = FrameLayout(this).apply {
            isClickable = true
            isFocusable = true
            contentDescription = "Toggle game haptics"
        }
        val hapticsIcon = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        hapticsBtn.addView(hapticsIcon, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
        fun paintHapticsBtn() {
            val on = GameSynthAudio.isHapticsEnabled(this)
            hapticsBtn.background = pillDrawable(
                if (on) (if (darkMode) "#062A20" else "#ECFDF5") else (if (darkMode) "#0E0E12" else "#FFFFFF"),
                if (on) "#10B981" else strokeHex(),
                10f
            )
            hapticsIcon.setImageDrawable(
                GameHubIcons.create(
                    GameHubIcons.Kind.HAPTICS,
                    Color.parseColor(if (on) "#10B981" else textSecondaryHex())
                )
            )
        }
        paintHapticsBtn()
        hapticsBtn.setOnClickListener {
            val next = !GameSynthAudio.isHapticsEnabled(this)
            GameSynthAudio.setHapticsEnabled(this, next)
            paintHapticsBtn()
            if (next) GameSynthAudio.vibrateIfEnabled(this, 18L)
        }
        row.addView(hapticsBtn, LinearLayout.LayoutParams(dp(44), dp(48)).apply { marginEnd = dp(6) })

        modeBadgeText = TextView(this).apply {
            text = if (isGamingPresetActive(this@GameHubActivity) && !duressDecoy) "GAME ON" else "READY"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.create("monospace", Typeface.BOLD)
            fontFeatureSettings = "tnum"
            setPadding(dp(9), dp(5), dp(9), dp(5))
            setTextColor(Color.parseColor("#06B6D4"))
            background = pillDrawable(if (darkMode) "#071B24" else "#ECFEFF", "#06B6D4", 12f)
        }
        row.addView(modeBadgeText)
        return row
    }

    private fun buildTabBar(): View {
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        val specs = listOf(
            Triple("Tools", GameHubIcons.Kind.CROSSHAIR, 0),
            Triple("Touch", GameHubIcons.Kind.SCREEN_TEST, 1),
            Triple("2048", GameHubIcons.Kind.GAME_2048, 2),
            Triple("React", GameHubIcons.Kind.REACTION, 3),
            Triple("Snake", GameHubIcons.Kind.SNAKE, 4),
            Triple("Drop", GameHubIcons.Kind.MARBLE_DROP, 5),
            Triple("Bricks", GameHubIcons.Kind.BRICK_BREAKER, 6)
        )
        val btns = ArrayList<LinearLayout>()
        val labels = ArrayList<TextView>()
        val icons = ArrayList<ImageView>()

        specs.forEach { (label, kind, idx) ->
            val btn = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                minimumHeight = dp(48)
                minimumWidth = dp(72)
                setPadding(dp(11), dp(6), dp(11), dp(6))
                setOnClickListener { selectTab(idx) }
            }
            val iv = ImageView(this).apply {
                setImageDrawable(GameHubIcons.create(kind, Color.parseColor(textSecondaryHex())))
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            val tv = TextView(this).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                maxLines = 1
                setPadding(dp(5), 0, 0, 0)
            }
            btn.addView(iv, LinearLayout.LayoutParams(dp(16), dp(16)))
            btn.addView(tv)
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(48)).apply {
                marginStart = dp(3)
                marginEnd = dp(3)
            }
            bar.addView(btn, lp)
            btns.add(btn)
            labels.add(tv)
            icons.add(iv)
        }
        tabButtons = btns
        tabLabels = labels
        tabIcons = icons
        scroll.addView(bar)
        return scroll
    }

    private fun selectTab(idx: Int) {
        if (activeTab == 1 && idx != 1 && touchTestView?.isDeadPixelMode() == true) {
            touchTestView?.setDeadPixelMode(false)
        }
        if (activeTab == 2 && idx != 2) {
            game2048View?.saveNow()
        }
        if (activeTab == 3 && idx != 3) {
            reactionView?.pause()
        }
        if (activeTab == 4 && idx != 4) {
            snakeView?.pause()
        }
        if (activeTab == 5 && idx != 5) {
            marbleView?.pause()
        }
        if (activeTab == 6 && idx != 6) {
            brickBreakerView?.pause()
        }
        activeTab = idx.coerceIn(0, 6)

        val kinds = listOf(
            GameHubIcons.Kind.CROSSHAIR,
            GameHubIcons.Kind.SCREEN_TEST,
            GameHubIcons.Kind.GAME_2048,
            GameHubIcons.Kind.REACTION,
            GameHubIcons.Kind.SNAKE,
            GameHubIcons.Kind.MARBLE_DROP,
            GameHubIcons.Kind.BRICK_BREAKER
        )
        tabButtons.forEachIndexed { i, btn ->
            val selected = i == activeTab
            val fg = if (selected) Color.parseColor("#06B6D4") else Color.parseColor(textSecondaryHex())
            btn.background = pillDrawable(
                fillHex = if (selected) (if (darkMode) "#071B24" else "#ECFEFF") else (if (darkMode) "#0E0E12" else "#FFFFFF"),
                stroke = if (selected) "#06B6D4" else strokeHex(),
                radiusDp = 12f
            )
            tabLabels[i].setTextColor(fg)
            tabIcons[i].setImageDrawable(GameHubIcons.create(kinds[i], fg))
        }

        contentHost.removeAllViews()
        val view = when (activeTab) {
            0 -> buildUtilitiesTab()
            1 -> buildTouchTestTab()
            2 -> buildGame2048Tab()
            3 -> buildReactionTab()
            4 -> buildSnakeTab()
            5 -> buildMarbleDropTab()
            else -> buildBrickBreakerTab()
        }
        contentHost.addView(
            view,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        )
    }

    private fun buildUtilitiesTab(): View {
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(24))
        }

        if (duressDecoy) {
            val notice = buildCard()
            notice.addView(cardTitle("Standard Mode"))
            notice.addView(cardSubtitle("Overlay controls and saved records are unavailable in this session."))
            col.addView(notice, cardParams())
            scroll.addView(col)
            return scroll
        }

        // Card 1: Gaming Preset Quick Toggle
        val gameCard = buildCard()
        val gameRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val gameTextCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        gameTextCol.addView(cardTitle("Gaming Preset"))
        val gameSub = cardSubtitle("Saves your active preset and switches to Gaming (#06B6D4)")
        gameTextCol.addView(gameSub)
        gameRow.addView(gameTextCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val gameSwitch = Switch(this).apply {
            isChecked = isGamingPresetActive(this@GameHubActivity)
            minimumHeight = dp(48)
            minimumWidth = dp(48)
            setOnCheckedChangeListener { _, checked ->
                val current = isGamingPresetActive(this@GameHubActivity)
                if (checked != current) {
                    toggleGamingPreset(this@GameHubActivity)
                }
                refreshModeBadge()
                gameSub.text = if (isGamingPresetActive(this@GameHubActivity)) {
                    "Active · toggle off to restore previous preset"
                } else {
                    "Saves your active preset and switches to Gaming (#06B6D4)"
                }
            }
        }
        gameRow.addView(gameSwitch)
        gameCard.addView(gameRow)
        col.addView(gameCard, cardParams())

        // Card 2: 5-Card Arcade Launcher Deck
        val arcadeCard = buildCard()
        arcadeCard.addView(cardTitle("Arcade Games"))
        arcadeCard.addView(cardSubtitle("Instant-launch offline mini-games (0 MB standby memory)"))

        val hubPrefs = applicationContext.getSharedPreferences(CrosshairOverlayController.PREFS_NAME, Context.MODE_PRIVATE)
        val best2048Text = TextView(this)
        val bestReactText = TextView(this)
        val bestSnakeText = TextView(this)
        val bestMarbleText = TextView(this)
        val bestBrickText = TextView(this)

        fun refreshArcadeStats() {
            val e2048 = Game2048Engine().apply {
                deserialize(hubPrefs.getString(Game2048View.KEY_2048_STATE, null))
            }
            val eReact = ReactionTrainerEngine().apply {
                deserialize(hubPrefs.getString(ReactionGameView.KEY_REACTION_STATS, null))
            }
            val snakeBest = hubPrefs.getInt(SnakeGameView.KEY_SNAKE_HIGH_SCORE, 0)
            val marbleBest = hubPrefs.getInt(MarbleDropView.KEY_MARBLE_HIGH_SCORE, 0)
            val brickBest = hubPrefs.getInt(BrickBreakerView.KEY_BRICK_HIGH_SCORE, 0)
            val brickLvl = hubPrefs.getInt(BrickBreakerView.KEY_BRICK_MAX_LEVEL, 1)

            best2048Text.text = "Best ${e2048.bestScore} · 4x4 / 5x5"
            bestReactText.text = eReact.bestMs?.let { "Best ${it}ms · ${eReact.tierLabel()}" } ?: "3 reflex modes"
            bestSnakeText.text = "Best $snakeBest · Golden & Frost"
            bestMarbleText.text = "Best $marbleBest · 3x Fever"
            bestBrickText.text = "Best $brickBest · Lv $brickLvl"
        }
        refreshArcadeStats()

        fun deckCard(
            title: String,
            subView: TextView,
            kind: GameHubIcons.Kind,
            accentHex: String,
            tabIdx: Int
        ): LinearLayout {
            return LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(10), dp(10), dp(10))
                background = pillDrawable(if (darkMode) "#111520" else "#F8FAFC", accentHex, 12f)
                isClickable = true
                isFocusable = true
                minimumHeight = dp(68)
                setOnClickListener { selectTab(tabIdx) }
                val top = LinearLayout(this@GameHubActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                top.addView(
                    ImageView(this@GameHubActivity).apply {
                        setImageDrawable(GameHubIcons.create(kind, Color.parseColor(accentHex)))
                        scaleType = ImageView.ScaleType.FIT_CENTER
                    },
                    LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(6) }
                )
                top.addView(
                    TextView(this@GameHubActivity).apply {
                        text = title
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                        setTextColor(Color.parseColor(textPrimaryHex()))
                    }
                )
                addView(top)
                subView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                subView.typeface = Typeface.create("monospace", Typeface.NORMAL)
                subView.fontFeatureSettings = "tnum"
                subView.setTextColor(Color.parseColor(textSecondaryHex()))
                subView.setPadding(0, dp(4), 0, 0)
                addView(subView)
            }
        }

        val deckRow1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, dp(6))
        }
        deckRow1.addView(
            deckCard("2048", best2048Text, GameHubIcons.Kind.GAME_2048, "#06B6D4", 2),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) }
        )
        deckRow1.addView(
            deckCard("Reaction", bestReactText, GameHubIcons.Kind.REACTION, "#10B981", 3),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(4) }
        )
        arcadeCard.addView(deckRow1)

        val deckRow2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(6))
        }
        deckRow2.addView(
            deckCard("Neon Snake", bestSnakeText, GameHubIcons.Kind.SNAKE, "#22D3EE", 4),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) }
        )
        deckRow2.addView(
            deckCard("Marble Drop", bestMarbleText, GameHubIcons.Kind.MARBLE_DROP, "#F59E0B", 5),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(4) }
        )
        arcadeCard.addView(deckRow2)

        arcadeCard.addView(
            deckCard("Brick Breaker", bestBrickText, GameHubIcons.Kind.BRICK_BREAKER, "#EC4899", 6),
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        col.addView(arcadeCard, cardParams())

        // Card 2-v7.5: Chess Studio Hero + Scalable 2-Column Category Lobby + Daily Streak Strip
        col.addView(
            com.example.floatingvolume.gamehub.games.GameHubExpansionLobby.buildExpansionSection(
                context = this,
                darkMode = darkMode,
                onLaunch2048 = { selectTab(2) }
            ),
            cardParams()
        )

        // Card 2b: 2-Player Split-Screen Reaction Duel
        val duelCard = buildCard()
        duelCard.addView(cardTitle("2-Player Reaction Duel"))
        duelCard.addView(cardSubtitle("Face-to-face split-screen duel with P2 rotated 180°"))
        val duelBtn = actionButton("Launch 2P Duel", GameHubIcons.Kind.REACTION)
        duelBtn.setOnClickListener { showReactionDuelModal() }
        duelCard.addView(duelBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48)).apply { topMargin = dp(8) })
        col.addView(duelCard, cardParams())

        // Card 2c: Trophy Case (12 Achievements)
        val trophyCard = buildCard()
        val unlockedCount = AchievementStore.loadUnlocked(this).size
        trophyCard.addView(cardTitle("Trophy Case · $unlockedCount / ${AchievementEngine.ALL_ACHIEVEMENTS.size}"))
        trophyCard.addView(cardSubtitle("Offline milestones unlocked across Arcade & Daily Seeds"))
        val trophyBtn = actionButton("View All Trophies", GameHubIcons.Kind.GAME_2048)
        trophyBtn.setOnClickListener { showTrophyCaseModal() }
        trophyCard.addView(trophyBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48)).apply { topMargin = dp(8) })
        col.addView(trophyCard, cardParams())

        // Card 2d: Offline Top-5 Leaderboards
        val boardCard = buildCard()
        boardCard.addView(cardTitle("Top-5 Leaderboards"))
        boardCard.addView(cardSubtitle("Local high scores stored privately on this device"))
        val boardBtn = actionButton("Open Rankings", GameHubIcons.Kind.BRICK_BREAKER)
        boardBtn.setOnClickListener { showLeaderboardsModal() }
        boardCard.addView(boardBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48)).apply { topMargin = dp(8) })
        col.addView(boardCard, cardParams())

        // Card 3: Floating Crosshair
        val crossCard = buildCard()
        val crossHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val crossTitleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        crossTitleCol.addView(cardTitle("Floating Crosshair"))
        val crossStatus = cardSubtitle("Non-touchable overlay centered across rotations")
        crossTitleCol.addView(crossStatus)
        crossHeader.addView(crossTitleCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val crossSwitch = Switch(this).apply {
            minimumHeight = dp(48)
            minimumWidth = dp(48)
            isChecked = CrosshairOverlayController.isCrosshairActive()
        }
        crossHeader.addView(crossSwitch)
        crossCard.addView(crossHeader)

        var cfg = CrosshairOverlayController.loadConfig(this)

        // Overlay permission hint row (shown only if ungranted)
        val permHint = buildPermissionRow()
        crossCard.addView(permHint)

        // Style selector
        crossCard.addView(sectionLabel("Style"))
        val styleRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val styleViews = mutableListOf<TextView>()
        CrosshairConfig.CrosshairStyle.values().forEach { st ->
            val tv = TextView(this).apply {
                text = st.label
                gravity = Gravity.CENTER
                minimumHeight = dp(44)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    cfg = cfg.copy(style = st)
                    CrosshairOverlayController.saveConfig(this@GameHubActivity, cfg)
                    paintStyleChips(styleViews, cfg.style)
                }
            }
            styleRow.addView(tv, LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                marginStart = dp(2)
                marginEnd = dp(2)
            })
            styleViews.add(tv)
        }
        paintStyleChips(styleViews, cfg.style)
        crossCard.addView(styleRow)

        // Color selector
        crossCard.addView(sectionLabel("Color"))
        val colorRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val colorViews = mutableListOf<TextView>()
        CrosshairConfig.CrosshairColor.values().forEach { colOpt ->
            val tv = TextView(this).apply {
                text = colOpt.label
                gravity = Gravity.CENTER
                minimumHeight = dp(44)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    cfg = cfg.copy(color = colOpt)
                    CrosshairOverlayController.saveConfig(this@GameHubActivity, cfg)
                    paintColorChips(colorViews, cfg.color)
                }
            }
            colorRow.addView(tv, LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                marginStart = dp(2)
                marginEnd = dp(2)
            })
            colorViews.add(tv)
        }
        paintColorChips(colorViews, cfg.color)
        crossCard.addView(colorRow)

        // Size slider
        val sizeLabel = sectionLabel("Size · ${cfg.sizeDp} dp")
        crossCard.addView(sizeLabel)
        val sizeSeek = SeekBar(this).apply {
            max = CrosshairConfig.MAX_SIZE_DP - CrosshairConfig.MIN_SIZE_DP
            progress = cfg.sizeDp - CrosshairConfig.MIN_SIZE_DP
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, value: Int, fromUser: Boolean) {
                    val dpVal = CrosshairConfig.MIN_SIZE_DP + value
                    sizeLabel.text = "Size · $dpVal dp"
                    if (fromUser) {
                        cfg = cfg.copy(sizeDp = dpVal)
                        CrosshairOverlayController.saveConfig(this@GameHubActivity, cfg)
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) = Unit
                override fun onStopTrackingTouch(sb: SeekBar?) = Unit
            })
        }
        crossCard.addView(sizeSeek)

        // Opacity slider
        val opacityLabel = sectionLabel("Opacity · ${cfg.opacityPct}%")
        crossCard.addView(opacityLabel)
        val opacitySeek = SeekBar(this).apply {
            max = CrosshairConfig.MAX_OPACITY_PCT - CrosshairConfig.MIN_OPACITY_PCT
            progress = cfg.opacityPct - CrosshairConfig.MIN_OPACITY_PCT
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, value: Int, fromUser: Boolean) {
                    val pct = CrosshairConfig.MIN_OPACITY_PCT + value
                    opacityLabel.text = "Opacity · $pct%"
                    if (fromUser) {
                        cfg = cfg.copy(opacityPct = pct)
                        CrosshairOverlayController.saveConfig(this@GameHubActivity, cfg)
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) = Unit
                override fun onStopTrackingTouch(sb: SeekBar?) = Unit
            })
        }
        crossCard.addView(opacitySeek)

        // Offset nudge row
        val offsetLabel = sectionLabel("Offset · X ${cfg.offsetXDp} dp · Y ${cfg.offsetYDp} dp")
        crossCard.addView(offsetLabel)
        val nudgeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun nudgeBtn(label: String, dx: Int, dy: Int, reset: Boolean = false): TextView {
            return TextView(this).apply {
                text = label
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.create("monospace", Typeface.BOLD)
                setTextColor(Color.parseColor(textPrimaryHex()))
                background = pillDrawable(if (darkMode) "#131620" else "#F1F5F9", strokeHex(), 10f)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    cfg = if (reset) cfg.copy(offsetXDp = 0, offsetYDp = 0)
                    else cfg.copy(offsetXDp = cfg.offsetXDp + dx, offsetYDp = cfg.offsetYDp + dy).normalized()
                    offsetLabel.text = "Offset · X ${cfg.offsetXDp} dp · Y ${cfg.offsetYDp} dp"
                    CrosshairOverlayController.saveConfig(this@GameHubActivity, cfg)
                }
            }
        }
        listOf(
            nudgeBtn("X-", -2, 0),
            nudgeBtn("X+", 2, 0),
            nudgeBtn("Y-", 0, -2),
            nudgeBtn("Y+", 0, 2),
            nudgeBtn("0,0", 0, 0, reset = true)
        ).forEach { b ->
            nudgeRow.addView(b, LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                marginStart = dp(2)
                marginEnd = dp(2)
            })
        }
        crossCard.addView(nudgeRow)

        crossSwitch.setOnCheckedChangeListener { _, checked ->
            if (checked) {
                if (!CrosshairOverlayController.canDrawOverlays(this)) {
                    crossSwitch.isChecked = false
                    openOverlayPermissionSettings()
                    return@setOnCheckedChangeListener
                }
                val ok = CrosshairOverlayController.showCrosshair(this)
                if (!ok) crossSwitch.isChecked = false
            } else {
                CrosshairOverlayController.hideCrosshair(this)
            }
            utilitiesStatusRefresh?.invoke()
        }
        col.addView(crossCard, cardParams())

        // Card 4: Touch-Lock Overlay
        val lockCard = buildCard()
        lockCard.addView(cardTitle("Touch-Lock Overlay"))
        lockCard.addView(cardSubtitle("Blocks accidental taps while watching or AFK. Hold bottom-right ring 2s or press Back to unlock."))

        val dimRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        val dimLbl = TextView(this).apply {
            text = "OLED black dim layer"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.parseColor(textPrimaryHex()))
        }
        dimRow.addView(dimLbl, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val dimSwitch = Switch(this).apply {
            minimumHeight = dp(48)
            minimumWidth = dp(48)
            isChecked = CrosshairOverlayController.isOledDimEnabled(this@GameHubActivity)
            setOnCheckedChangeListener { _, checked ->
                CrosshairOverlayController.setOledDimEnabled(this@GameHubActivity, checked)
            }
        }
        dimRow.addView(dimSwitch)
        lockCard.addView(dimRow)

        val lockBtn = TextView(this).apply {
            text = if (CrosshairOverlayController.isTouchLockActive()) "Stop Touch-Lock" else "Start Touch-Lock"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = pillDrawable("#2563EB", "#3B82F6", 12f)
            isClickable = true
            isFocusable = true
            setOnClickListener {
                if (CrosshairOverlayController.isTouchLockActive()) {
                    CrosshairOverlayController.hideTouchLock()
                } else {
                    if (!CrosshairOverlayController.canDrawOverlays(this@GameHubActivity)) {
                        openOverlayPermissionSettings()
                        return@setOnClickListener
                    }
                    CrosshairOverlayController.showTouchLock(this@GameHubActivity)
                }
                utilitiesStatusRefresh?.invoke()
            }
        }
        lockCard.addView(lockBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48)).apply {
            topMargin = dp(6)
        })
        col.addView(lockCard, cardParams())

        utilitiesStatusRefresh = {
            val canOverlay = CrosshairOverlayController.canDrawOverlays(this)
            permHint.visibility = if (canOverlay) View.GONE else View.VISIBLE
            val chActive = CrosshairOverlayController.isCrosshairActive()
            if (crossSwitch.isChecked != chActive) crossSwitch.isChecked = chActive
            crossStatus.text = if (chActive) "Active on screen" else "Non-touchable overlay centered across rotations"
            lockBtn.text = if (CrosshairOverlayController.isTouchLockActive()) "Stop Touch-Lock" else "Start Touch-Lock"
            val gamingActive = isGamingPresetActive(this)
            if (gameSwitch.isChecked != gamingActive) gameSwitch.isChecked = gamingActive
            refreshModeBadge()
            refreshArcadeStats()
        }
        utilitiesStatusRefresh?.invoke()

        scroll.addView(col)
        return scroll
    }

    private fun buildTouchTestTab(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(12))
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        val telemetry = TextView(this).apply {
            text = "Touch: 0 · 0 Hz"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("monospace", Typeface.BOLD)
            fontFeatureSettings = "tnum"
            setTextColor(Color.parseColor("#06B6D4"))
        }
        bar.addView(telemetry, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val modeBtn = TextView(this).apply {
            text = "Dead-Pixel Cycle"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(Color.parseColor(textPrimaryHex()))
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = pillDrawable(if (darkMode) "#0E0E12" else "#FFFFFF", strokeHex(), 10f)
            isClickable = true
            isFocusable = true
        }
        bar.addView(modeBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(48)))
        col.addView(bar)

        val testView = TouchTestView(
            context = this,
            darkMode = darkMode,
            onStatsUpdated = { active, estHz, refreshHz ->
                telemetry.text = "Pts: $active · Touch: ${estHz}Hz · Disp: ${refreshHz}Hz"
            },
            onDeadPixelModeChanged = { enabled ->
                toggleImmersiveBars(enabled)
                bar.visibility = if (enabled) View.GONE else View.VISIBLE
                modeBtn.text = if (enabled) "Multi-Touch" else "Dead-Pixel Cycle"
            }
        )
        modeBtn.setOnClickListener {
            testView.setDeadPixelMode(!testView.isDeadPixelMode())
        }
        touchTestView = testView
        telemetry.text = "Pts: 0 · Disp: ${testView.queryRefreshRateHz()}Hz · ${testView.queryResolutionLabel()}"

        col.addView(testView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        return col
    }

    private fun buildGame2048Tab(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(14), dp(12), dp(14), dp(16))
        }
        val statsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val scoreText = metricChip("SCORE", "0")
        val bestText = metricChip("BEST", "0")
        val chip4x4 = TextView(this).apply {
            text = "4×4"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("monospace", Typeface.BOLD)
            isClickable = true
            isFocusable = true
        }
        val chip5x5 = TextView(this).apply {
            text = "5×5"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("monospace", Typeface.BOLD)
            isClickable = true
            isFocusable = true
        }
        statsRow.addView(scoreText.first, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(4)
        })
        statsRow.addView(bestText.first, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = dp(4)
            marginEnd = dp(6)
        })
        statsRow.addView(chip4x4, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(4) })
        statsRow.addView(chip5x5, LinearLayout.LayoutParams(dp(48), dp(48)))
        col.addView(statsRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        val undoBtn = actionButton("Undo", GameHubIcons.Kind.UNDO)
        val resetBtn = actionButton("New Game", GameHubIcons.Kind.RESET)

        val board = Game2048View(
            context = this,
            darkMode = darkMode,
            readOnlyDecoy = duressDecoy,
            onStateChanged = { score, best, canUndo, _ ->
                scoreText.second.text = score.toString()
                bestText.second.text = best.toString()
                undoBtn.alpha = if (canUndo) 1f else 0.45f
                undoBtn.isEnabled = canUndo
            }
        )
        fun paintSizeChips() {
            val g = board.gridSize()
            chip4x4.setTextColor(Color.parseColor(if (g == 4) "#06B6D4" else textSecondaryHex()))
            chip4x4.background = pillDrawable(
                if (g == 4) (if (darkMode) "#071B24" else "#ECFEFF") else (if (darkMode) "#0E0E12" else "#FFFFFF"),
                if (g == 4) "#06B6D4" else strokeHex(),
                10f
            )
            chip5x5.setTextColor(Color.parseColor(if (g == 5) "#06B6D4" else textSecondaryHex()))
            chip5x5.background = pillDrawable(
                if (g == 5) (if (darkMode) "#071B24" else "#ECFEFF") else (if (darkMode) "#0E0E12" else "#FFFFFF"),
                if (g == 5) "#06B6D4" else strokeHex(),
                10f
            )
        }
        paintSizeChips()
        chip4x4.setOnClickListener {
            board.setGridSize(4)
            paintSizeChips()
        }
        chip5x5.setOnClickListener {
            board.setGridSize(5)
            paintSizeChips()
        }
        game2048View = board
        undoBtn.setOnClickListener { board.undoMove() }
        resetBtn.setOnClickListener { board.restartGame() }

        val boardHolder = FrameLayout(this).apply {
            setPadding(0, dp(14), 0, dp(14))
        }
        boardHolder.addView(
            board,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        )
        col.addView(boardHolder, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val dailyBtn = actionButton("Daily Seed", GameHubIcons.Kind.GAME_2048)
        dailyBtn.setOnClickListener {
            val today = AchievementEngine.computeTodayYyyyMmDd()
            board.startDailyChallenge(today)
            setActionButtonLabel(dailyBtn, "Daily $today")
        }
        btnRow.addView(undoBtn, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(4) })
        btnRow.addView(dailyBtn, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginStart = dp(2); marginEnd = dp(2) })
        btnRow.addView(resetBtn, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginStart = dp(4) })
        col.addView(btnRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48)))
        return col
    }

    private fun buildReactionTab(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(16))
        }
        val statsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val lastChip = metricChip("LAST", "—")
        val avgChip = metricChip("AVG 5", "—")
        val bestChip = metricChip("BEST", "—")
        statsRow.addView(lastChip.first, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) })
        statsRow.addView(avgChip.first, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(4); marginEnd = dp(4) })
        statsRow.addView(bestChip.first, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(4) })
        col.addView(statsRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        val subStatsText = TextView(this).apply {
            text = "Med: — · Tier: Unranked · False: 0"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create("monospace", Typeface.BOLD)
            fontFeatureSettings = "tnum"
            setTextColor(Color.parseColor(textSecondaryHex()))
            setPadding(0, dp(6), 0, 0)
        }

        lateinit var rv: ReactionGameView
        rv = ReactionGameView(
            context = this,
            darkMode = darkMode,
            readOnlyDecoy = duressDecoy,
            onStatsChanged = { lastMs, avg5Ms, bestMs, _ ->
                lastChip.second.text = if (lastMs != null) "${lastMs}ms" else "—"
                avgChip.second.text = if (avg5Ms != null) "${avg5Ms}ms" else "—"
                bestChip.second.text = if (bestMs != null) "${bestMs}ms" else "—"
                val med = rv.medianMs()?.let { "${it}ms" } ?: "—"
                subStatsText.text = "Med: $med · ${rv.tierLabel()} · False: ${rv.falseStarts()}"
                if (!duressDecoy && lastMs != null && lastMs > 0L) {
                    val lastMsInt = lastMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    AchievementStore.recordMetric(this, "reaction", lastMsInt, 0)
                    LeaderboardStore.submitScore(this, LeaderboardStore.BOARD_REACTION, lastMsInt, rv.mode.label)
                }
            }
        )
        reactionView = rv

        val modeChips = ArrayList<TextView>()
        ReactionGameView.Mode.values().forEach { m ->
            val chip = TextView(this).apply {
                text = m.label
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    rv.setMode(m)
                    ReactionGameView.Mode.values().forEachIndexed { idx, opt ->
                        val active = opt == rv.mode
                        modeChips[idx].setTextColor(Color.parseColor(if (active) "#06B6D4" else textSecondaryHex()))
                        modeChips[idx].background = pillDrawable(
                            if (active) (if (darkMode) "#071B24" else "#ECFEFF") else (if (darkMode) "#0E0E12" else "#FFFFFF"),
                            if (active) "#06B6D4" else strokeHex(),
                            10f
                        )
                    }
                }
            }
            modeChips.add(chip)
            modeRow.addView(chip, LinearLayout.LayoutParams(0, dp(40), 1f).apply {
                marginStart = dp(2)
                marginEnd = dp(2)
            })
        }
        ReactionGameView.Mode.values().forEachIndexed { idx, opt ->
            val active = opt == rv.mode
            modeChips[idx].setTextColor(Color.parseColor(if (active) "#06B6D4" else textSecondaryHex()))
            modeChips[idx].background = pillDrawable(
                if (active) (if (darkMode) "#071B24" else "#ECFEFF") else (if (darkMode) "#0E0E12" else "#FFFFFF"),
                if (active) "#06B6D4" else strokeHex(),
                10f
            )
        }
        col.addView(modeRow)
        col.addView(subStatsText)

        col.addView(
            rv,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                topMargin = dp(10)
                bottomMargin = dp(12)
            }
        )

        val resetBtn = actionButton("Reset Stats", GameHubIcons.Kind.RESET)
        resetBtn.setOnClickListener { rv.resetStats() }
        col.addView(resetBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48)))
        return col
    }

    private fun buildSnakeTab(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(14))
        }
        val statsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val scoreChip = metricChip("SCORE", "0")
        val bestChip = metricChip("BEST", "0")
        val speedChip = metricChip("SPEED", "0%")
        statsRow.addView(scoreChip.first, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) })
        statsRow.addView(bestChip.first, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(4); marginEnd = dp(4) })
        statsRow.addView(speedChip.first, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(4) })
        col.addView(statsRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        val sv = SnakeGameView(
            context = this,
            darkMode = darkMode,
            readOnlyDecoy = duressDecoy,
            onStateChanged = { score, best, speedPct, _, gameOver ->
                scoreChip.second.text = score.toString()
                bestChip.second.text = best.toString()
                speedChip.second.text = "$speedPct%"
                if (!duressDecoy && gameOver && score > 0) {
                    AchievementStore.recordMetric(this, "snake", score, speedPct)
                    LeaderboardStore.submitScore(this, LeaderboardStore.BOARD_SNAKE, score, "Speed $speedPct%")
                }
            }
        )
        snakeView?.release()
        snakeView = sv
        col.addView(
            sv,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                topMargin = dp(10)
                bottomMargin = dp(10)
            }
        )

        var showDpad = false
        val dpadRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(0, 0, 0, dp(8))
        }
        listOf(
            "LEFT" to SnakeEngine.Direction.LEFT,
            "UP" to SnakeEngine.Direction.UP,
            "DOWN" to SnakeEngine.Direction.DOWN,
            "RIGHT" to SnakeEngine.Direction.RIGHT
        ).forEach { (lbl, dir) ->
            val b = TextView(this).apply {
                text = lbl
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.create("monospace", Typeface.BOLD)
                setTextColor(Color.parseColor(textPrimaryHex()))
                background = pillDrawable(if (darkMode) "#111520" else "#FFFFFF", "#06B6D4", 10f)
                isClickable = true
                isFocusable = true
                setOnClickListener { sv.steer(dir) }
            }
            dpadRow.addView(b, LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                marginStart = dp(3)
                marginEnd = dp(3)
            })
        }
        col.addView(dpadRow)

        val ctrlRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val pauseBtn = FrameLayout(this).apply {
            isClickable = true
            isFocusable = true
            contentDescription = "Pause or resume Snake"
        }
        val pauseIcon = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        pauseBtn.addView(pauseIcon, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
        fun paintPause() {
            val p = sv.isPaused()
            pauseBtn.background = pillDrawable(if (darkMode) "#0E0E12" else "#FFFFFF", strokeHex(), 12f)
            pauseIcon.setImageDrawable(
                GameHubIcons.create(
                    if (p) GameHubIcons.Kind.PLAY else GameHubIcons.Kind.PAUSE,
                    Color.parseColor("#06B6D4")
                )
            )
        }
        paintPause()
        pauseBtn.setOnClickListener {
            sv.togglePause()
            paintPause()
        }

        val wrapChip = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create("monospace", Typeface.BOLD)
            isClickable = true
            isFocusable = true
        }
        fun paintWrap() {
            val w = sv.isWrapWalls()
            wrapChip.text = if (w) "Wrap" else "Walls"
            wrapChip.setTextColor(Color.parseColor(if (w) "#10B981" else textPrimaryHex()))
            wrapChip.background = pillDrawable(
                if (w) (if (darkMode) "#062A20" else "#ECFDF5") else (if (darkMode) "#0E0E12" else "#FFFFFF"),
                if (w) "#10B981" else strokeHex(),
                12f
            )
        }
        paintWrap()
        wrapChip.setOnClickListener {
            sv.setWrapWalls(!sv.isWrapWalls())
            paintWrap()
        }

        val dpadToggle = TextView(this).apply {
            text = "D-Pad"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create("monospace", Typeface.BOLD)
            isClickable = true
            isFocusable = true
        }
        fun paintDpad() {
            dpadToggle.setTextColor(Color.parseColor(if (showDpad) "#06B6D4" else textSecondaryHex()))
            dpadToggle.background = pillDrawable(
                if (showDpad) (if (darkMode) "#071B24" else "#ECFEFF") else (if (darkMode) "#0E0E12" else "#FFFFFF"),
                if (showDpad) "#06B6D4" else strokeHex(),
                12f
            )
        }
        paintDpad()
        dpadToggle.setOnClickListener {
            showDpad = !showDpad
            dpadRow.visibility = if (showDpad) View.VISIBLE else View.GONE
            paintDpad()
        }

        val restartBtn = actionButton("Restart", GameHubIcons.Kind.RESET)
        restartBtn.setOnClickListener {
            sv.restartGame()
            paintPause()
        }

        ctrlRow.addView(pauseBtn, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(4) })
        ctrlRow.addView(wrapChip, LinearLayout.LayoutParams(0, dp(48), 0.9f).apply { marginEnd = dp(4) })
        ctrlRow.addView(dpadToggle, LinearLayout.LayoutParams(0, dp(48), 0.9f).apply { marginEnd = dp(4) })
        ctrlRow.addView(restartBtn, LinearLayout.LayoutParams(0, dp(48), 1.3f))
        col.addView(ctrlRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48)))

        sv.resume()
        return col
    }

    private fun buildMarbleDropTab(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(14))
        }
        val statsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val scoreChip = metricChip("SCORE", "0")
        val bestChip = metricChip("BEST", "0")
        val comboChip = metricChip("COMBO", "x1")
        statsRow.addView(scoreChip.first, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) })
        statsRow.addView(bestChip.first, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(4); marginEnd = dp(4) })
        statsRow.addView(comboChip.first, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(4) })
        col.addView(statsRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        lateinit var mv: MarbleDropView
        mv = MarbleDropView(
            context = this,
            darkMode = darkMode,
            readOnlyDecoy = duressDecoy,
            onStateChanged = { score, high, combo, active, queued ->
                scoreChip.second.text = score.toString()
                bestChip.second.text = high.toString()
                comboChip.second.text = "x${maxOf(1, combo)}"
                if (!duressDecoy && active == 0 && queued == 0 && score > 0) {
                    AchievementStore.recordMetric(this, "marble", score, combo)
                    LeaderboardStore.submitScore(this, LeaderboardStore.BOARD_MARBLE, score, "x${maxOf(1, combo)} combo")
                }
            }
        )
        marbleView?.release()
        marbleView = mv

        val layoutRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        val layoutChips = ArrayList<TextView>()
        MarbleDropEngine.BoardLayout.values().forEach { bl ->
            val chip = TextView(this).apply {
                text = bl.label
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    mv.setBoardLayout(bl)
                    MarbleDropEngine.BoardLayout.values().forEachIndexed { idx, opt ->
                        val active = opt == mv.currentLayout()
                        layoutChips[idx].setTextColor(Color.parseColor(if (active) "#F59E0B" else textSecondaryHex()))
                        layoutChips[idx].background = pillDrawable(
                            if (active) (if (darkMode) "#2A1B06" else "#FEF3C7") else (if (darkMode) "#0E0E12" else "#FFFFFF"),
                            if (active) "#F59E0B" else strokeHex(),
                            10f
                        )
                    }
                }
            }
            layoutChips.add(chip)
            layoutRow.addView(chip, LinearLayout.LayoutParams(0, dp(40), 1f).apply {
                marginStart = dp(2)
                marginEnd = dp(2)
            })
        }
        MarbleDropEngine.BoardLayout.values().forEachIndexed { idx, opt ->
            val active = opt == mv.currentLayout()
            layoutChips[idx].setTextColor(Color.parseColor(if (active) "#F59E0B" else textSecondaryHex()))
            layoutChips[idx].background = pillDrawable(
                if (active) (if (darkMode) "#2A1B06" else "#FEF3C7") else (if (darkMode) "#0E0E12" else "#FFFFFF"),
                if (active) "#F59E0B" else strokeHex(),
                10f
            )
        }
        col.addView(layoutRow)

        col.addView(
            mv,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                topMargin = dp(10)
                bottomMargin = dp(10)
            }
        )

        val hintText = TextView(this).apply {
            text = "Drag to aim · Hit moving Golden peg for 3x Fever"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create("monospace", Typeface.NORMAL)
            setTextColor(Color.parseColor(textSecondaryHex()))
            setPadding(0, 0, 0, dp(8))
        }
        col.addView(hintText)

        val resetBtn = actionButton("Reset Board", GameHubIcons.Kind.RESET)
        resetBtn.setOnClickListener { mv.resetGame() }
        col.addView(resetBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48)))
        mv.resume()
        return col
    }

    private fun buildBrickBreakerTab(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(14))
        }
        val statsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val scoreChip = metricChip("SCORE", "0")
        val bestChip = metricChip("BEST", "0")
        val lvlChip = metricChip("LVL", "1")
        val livesChip = metricChip("LIVES", "3")
        statsRow.addView(scoreChip.first, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.1f).apply { marginEnd = dp(3) })
        statsRow.addView(bestChip.first, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.1f).apply { marginStart = dp(3); marginEnd = dp(3) })
        statsRow.addView(lvlChip.first, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.8f).apply { marginStart = dp(3); marginEnd = dp(3) })
        statsRow.addView(livesChip.first, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.8f).apply { marginStart = dp(3) })
        col.addView(statsRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        val levelScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, dp(8), 0, 0)
        }
        val levelRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        levelScroll.addView(levelRow)
        col.addView(levelScroll)

        lateinit var bv: BrickBreakerView
        fun rebuildLevelChips() {
            levelRow.removeAllViews()
            val maxLvl = bv.maxUnlockedLevel().coerceIn(1, 16)
            val curLvl = bv.currentLevel()
            for (l in 1..maxLvl) {
                val active = l == curLvl
                val chip = TextView(this).apply {
                    text = "L$l"
                    gravity = Gravity.CENTER
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    typeface = Typeface.create("monospace", Typeface.BOLD)
                    setPadding(dp(12), dp(6), dp(12), dp(6))
                    setTextColor(Color.parseColor(if (active) "#EC4899" else textSecondaryHex()))
                    background = pillDrawable(
                        if (active) (if (darkMode) "#280B1A" else "#FCE7F3") else (if (darkMode) "#0E0E12" else "#FFFFFF"),
                        if (active) "#EC4899" else strokeHex(),
                        10f
                    )
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        bv.selectLevel(l)
                        rebuildLevelChips()
                    }
                }
                levelRow.addView(chip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(38)).apply {
                    marginEnd = dp(4)
                })
            }
        }

        bv = BrickBreakerView(
            context = this,
            darkMode = darkMode,
            readOnlyDecoy = duressDecoy,
            onStateChanged = { score, best, level, lives, _ ->
                scoreChip.second.text = score.toString()
                bestChip.second.text = best.toString()
                lvlChip.second.text = level.toString()
                livesChip.second.text = lives.toString()
                rebuildLevelChips()
            }
        )
        brickBreakerView?.release()
        brickBreakerView = bv
        rebuildLevelChips()

        col.addView(
            bv,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                topMargin = dp(8)
                bottomMargin = dp(10)
            }
        )

        val ctrlRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val pauseBtn = FrameLayout(this).apply {
            isClickable = true
            isFocusable = true
            contentDescription = "Pause or resume Brick Breaker"
        }
        val pauseIcon = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        pauseBtn.addView(pauseIcon, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
        fun paintPause() {
            val p = bv.isPaused()
            pauseBtn.background = pillDrawable(if (darkMode) "#0E0E12" else "#FFFFFF", strokeHex(), 12f)
            pauseIcon.setImageDrawable(
                GameHubIcons.create(
                    if (p) GameHubIcons.Kind.PLAY else GameHubIcons.Kind.PAUSE,
                    Color.parseColor("#EC4899")
                )
            )
        }
        paintPause()
        pauseBtn.setOnClickListener {
            bv.togglePause()
            paintPause()
        }

        val dailyBtn = actionButton("Daily Seed", GameHubIcons.Kind.BRICK_BREAKER)
        dailyBtn.setOnClickListener {
            val today = AchievementEngine.computeTodayYyyyMmDd()
            bv.startDailyChallenge(today)
            setActionButtonLabel(dailyBtn, "Daily $today")
            paintPause()
        }

        val restartBtn = actionButton("New Game", GameHubIcons.Kind.RESET)
        restartBtn.setOnClickListener {
            bv.restartGame()
            setActionButtonLabel(dailyBtn, "Daily Seed")
            paintPause()
        }

        ctrlRow.addView(pauseBtn, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(6) })
        ctrlRow.addView(dailyBtn, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(6) })
        ctrlRow.addView(restartBtn, LinearLayout.LayoutParams(0, dp(48), 1f))
        col.addView(ctrlRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48)))

        bv.resume()
        return col
    }

    private fun showReactionDuelModal() {
        val d = android.app.Dialog(this)
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        d.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pillDrawable(if (darkMode) "#0E0E12" else "#FFFFFF", strokeHex(), 16f)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        val duel = ReactionDuelView(
            context = this,
            darkMode = darkMode,
            readOnlyDecoy = duressDecoy,
            onMatchEvent = { _, _, matchWinner, _ ->
                if (!duressDecoy && matchWinner != ReactionDuelEngine.Player.NONE) {
                    AchievementStore.recordMetric(this, "duel", 1, 0)
                }
            }
        )
        reactionDuelView?.release()
        reactionDuelView = duel
        box.addView(duel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(420)))
        val closeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8), 0, 0) }
        val resetBtn = actionButton("Reset", GameHubIcons.Kind.RESET)
        resetBtn.setOnClickListener { duel.resetDuel() }
        val closeBtn = actionButton("Close", GameHubIcons.Kind.CLOSE)
        closeBtn.setOnClickListener { d.dismiss() }
        closeRow.addView(resetBtn, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(6) })
        closeRow.addView(closeBtn, LinearLayout.LayoutParams(0, dp(48), 1f))
        box.addView(closeRow)
        d.setOnDismissListener {
            duel.release()
            if (reactionDuelView === duel) reactionDuelView = null
        }
        d.setContentView(box)
        d.window?.setLayout((resources.displayMetrics.widthPixels * 0.94f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        d.show()
    }

    private fun showTrophyCaseModal() {
        val unlocked = AchievementStore.loadUnlocked(this)
        val d = android.app.Dialog(this)
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        d.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pillDrawable(if (darkMode) "#0E0E12" else "#FFFFFF", strokeHex(), 16f)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        box.addView(cardTitle("Trophy Case (${unlocked.size} / ${AchievementEngine.ALL_ACHIEVEMENTS.size})"))
        val scroll = ScrollView(this)
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(8), 0, dp(8)) }
        AchievementEngine.ALL_ACHIEVEMENTS.forEach { ach ->
            val got = ach.id in unlocked
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = pillDrawable(if (darkMode) "#111520" else "#F8FAFC", if (got) "#10B981" else strokeHex(), 10f)
            }
            row.addView(TextView(this).apply {
                text = (if (got) "[UNLOCKED] " else "[LOCKED] ") + ach.title + " · " + ach.category
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                setTextColor(Color.parseColor(if (got) "#10B981" else textPrimaryHex()))
            })
            row.addView(TextView(this).apply {
                text = ach.description
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(Color.parseColor(textSecondaryHex()))
            })
            list.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) })
        }
        scroll.addView(list)
        box.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(340)))
        val closeBtn = actionButton("Done", GameHubIcons.Kind.CLOSE)
        closeBtn.setOnClickListener { d.dismiss() }
        box.addView(closeBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48)))
        d.setContentView(box)
        d.window?.setLayout((resources.displayMetrics.widthPixels * 0.92f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        d.show()
    }

    private fun showLeaderboardsModal() {
        val boards = listOf(
            LeaderboardStore.BOARD_2048 to "2048",
            LeaderboardStore.BOARD_REACTION to "Reaction (ms)",
            LeaderboardStore.BOARD_SNAKE to "Snake",
            LeaderboardStore.BOARD_MARBLE to "Marble",
            LeaderboardStore.BOARD_BRICK to "Bricks",
            LeaderboardStore.BOARD_MINESWEEPER to "Mines (s)",
            LeaderboardStore.BOARD_SUDOKU to "Sudoku (s)",
            LeaderboardStore.BOARD_CHECKERS to "Checkers",
            LeaderboardStore.BOARD_CONNECT4 to "Connect 4",
            LeaderboardStore.BOARD_SIMON to "Simon",
            LeaderboardStore.BOARD_NONOGRAM to "Nonogram"
        )
        val d = android.app.Dialog(this)
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        d.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pillDrawable(if (darkMode) "#0E0E12" else "#FFFFFF", strokeHex(), 16f)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        box.addView(cardTitle("Offline Top-5 Leaderboards"))
        val tabs = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; setPadding(0, dp(8), 0, dp(8)) }
        val tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tabs.addView(tabRow)
        box.addView(tabs)
        val rowsHost = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(rowsHost, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(240)))

        fun renderBoard(boardId: String, label: String) {
            rowsHost.removeAllViews()
            val entries = LeaderboardStore.loadTop5(this, boardId)
            if (entries.isEmpty()) {
                rowsHost.addView(cardSubtitle("No scores recorded yet for $label."))
                return
            }
            entries.forEachIndexed { idx, e ->
                val suffix = when (boardId) {
                    LeaderboardStore.BOARD_REACTION -> " ms"
                    LeaderboardStore.BOARD_MINESWEEPER, LeaderboardStore.BOARD_SUDOKU -> " s"
                    else -> ""
                }
                val tag = if (e.isDaily) " · DAILY" else ""
                val tv = TextView(this).apply {
                    text = "#${idx + 1}   ${e.score}$suffix   (${e.detail}$tag)"
                    typeface = Typeface.create("monospace", Typeface.BOLD)
                    fontFeatureSettings = "tnum"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    setTextColor(Color.parseColor(textPrimaryHex()))
                    setPadding(dp(10), dp(10), dp(10), dp(10))
                    background = pillDrawable(if (darkMode) "#111520" else "#F8FAFC", strokeHex(), 10f)
                }
                rowsHost.addView(tv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) })
            }
        }

        boards.forEachIndexed { i, (id, label) ->
            val chip = TextView(this).apply {
                text = label
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(8), dp(12), dp(8))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                setTextColor(Color.parseColor("#06B6D4"))
                background = pillDrawable(if (darkMode) "#111520" else "#F8FAFC", strokeHex(), 10f)
                isClickable = true; isFocusable = true
                setOnClickListener { renderBoard(id, label) }
            }
            tabRow.addView(chip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)).apply { marginEnd = dp(6) })
            if (i == 0) renderBoard(id, label)
        }
        val closeBtn = actionButton("Done", GameHubIcons.Kind.CLOSE)
        closeBtn.setOnClickListener { d.dismiss() }
        box.addView(closeBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48)))
        d.setContentView(box)
        d.window?.setLayout((resources.displayMetrics.widthPixels * 0.92f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        d.show()
    }

    private fun buildPermissionRow(): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = pillDrawable(if (darkMode) "#1C140A" else "#FEF3C7", "#F59E0B", 10f)
            visibility = if (CrosshairOverlayController.canDrawOverlays(this@GameHubActivity)) View.GONE else View.VISIBLE
        }
        val msg = TextView(this).apply {
            text = "Display-over-apps permission needed for overlays"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor(if (darkMode) "#FDE68A" else "#92400E"))
        }
        box.addView(msg, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val grantBtn = TextView(this).apply {
            text = "Grant"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(Color.BLACK)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = pillDrawable("#F59E0B", "#F59E0B", 8f)
            isClickable = true
            isFocusable = true
            setOnClickListener { openOverlayPermissionSettings() }
        }
        box.addView(grantBtn)
        return box
    }

    private fun openOverlayPermissionSettings() {
        runCatching {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }.onFailure {
            Toast.makeText(this, "Enable Display over other apps in Settings", Toast.LENGTH_SHORT).show()
        }
    }

    private fun refreshModeBadge() {
        if (!::modeBadgeText.isInitialized) return
        val active = isGamingPresetActive(this) && !duressDecoy
        modeBadgeText.text = if (active) "GAME ON" else "READY"
        modeBadgeText.setTextColor(Color.parseColor(if (active) "#06B6D4" else textSecondaryHex()))
        modeBadgeText.background = pillDrawable(
            fillHex = if (active) (if (darkMode) "#071B24" else "#ECFEFF") else (if (darkMode) "#0E0E12" else "#FFFFFF"),
            stroke = if (active) "#06B6D4" else strokeHex(),
            radiusDp = 12f
        )
    }

    private fun paintStyleChips(views: List<TextView>, selected: CrosshairConfig.CrosshairStyle) {
        CrosshairConfig.CrosshairStyle.values().forEachIndexed { idx, st ->
            val active = st == selected
            views[idx].setTextColor(Color.parseColor(if (active) "#06B6D4" else textSecondaryHex()))
            views[idx].background = pillDrawable(
                fillHex = if (active) (if (darkMode) "#071B24" else "#ECFEFF") else (if (darkMode) "#131620" else "#F1F5F9"),
                stroke = if (active) "#06B6D4" else strokeHex(),
                radiusDp = 10f
            )
        }
    }

    private fun paintColorChips(views: List<TextView>, selected: CrosshairConfig.CrosshairColor) {
        CrosshairConfig.CrosshairColor.values().forEachIndexed { idx, opt ->
            val active = opt == selected
            val hex = if (opt == CrosshairConfig.CrosshairColor.WHITE && !darkMode) "#0F172A" else opt.hex
            views[idx].setTextColor(Color.parseColor(if (active) hex else textSecondaryHex()))
            views[idx].background = pillDrawable(
                fillHex = if (darkMode) "#131620" else "#F1F5F9",
                stroke = if (active) hex else strokeHex(),
                radiusDp = 10f
            )
        }
    }

    private fun metricChip(title: String, initialValue: String): Pair<LinearLayout, TextView> {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = pillDrawable(if (darkMode) "#0E0E12" else "#FFFFFF", strokeHex(), 12f)
        }
        val label = TextView(this).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.create("monospace", Typeface.BOLD)
            setTextColor(Color.parseColor(textSecondaryHex()))
        }
        val value = TextView(this).apply {
            text = initialValue
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.create("monospace", Typeface.BOLD)
            fontFeatureSettings = "tnum"
            setTextColor(Color.parseColor(textPrimaryHex()))
        }
        box.addView(label)
        box.addView(value)
        return box to value
    }

    private fun actionButton(label: String, kind: GameHubIcons.Kind): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            background = pillDrawable(if (darkMode) "#0E0E12" else "#FFFFFF", strokeHex(), 12f)
            addView(
                ImageView(this@GameHubActivity).apply {
                    setImageDrawable(GameHubIcons.create(kind, Color.parseColor(textPrimaryHex())))
                },
                LinearLayout.LayoutParams(dp(18), dp(18))
            )
            addView(
                TextView(this@GameHubActivity).apply {
                    text = label
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    setTextColor(Color.parseColor(textPrimaryHex()))
                    setPadding(dp(8), 0, 0, 0)
                }
            )
        }
    }

    private fun setActionButtonLabel(btn: LinearLayout, label: String) {
        for (i in 0 until btn.childCount) {
            val child = btn.getChildAt(i)
            if (child is TextView) {
                child.text = label
                return
            }
        }
    }

    private fun buildCard(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = pillDrawable(if (darkMode) "#0E0E12" else "#FFFFFF", strokeHex(), 14f)
        }
    }

    private fun cardParams(): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) }
    }

    private fun cardTitle(textVal: String): TextView = TextView(this).apply {
        text = textVal
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        setTextColor(Color.parseColor(textPrimaryHex()))
    }

    private fun cardSubtitle(textVal: String): TextView = TextView(this).apply {
        text = textVal
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setTextColor(Color.parseColor(textSecondaryHex()))
        setPadding(0, dp(2), 0, 0)
    }

    private fun sectionLabel(textVal: String): TextView = TextView(this).apply {
        text = textVal
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        typeface = Typeface.create("monospace", Typeface.BOLD)
        fontFeatureSettings = "tnum"
        setTextColor(Color.parseColor(textSecondaryHex()))
        setPadding(0, dp(10), 0, dp(4))
    }

    private fun buildDivider(): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
        setBackgroundColor(Color.parseColor(if (darkMode) "#1E1E26" else "#E2E8F0"))
    }

    private fun pillDrawable(fillHex: String, stroke: String, radiusDp: Float): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            setStroke(dp(1), Color.parseColor(stroke))
            cornerRadius = dp(radiusDp.roundToInt()).toFloat()
        }
    }

    private fun bgScreenHex(): String = if (darkMode) "#000000" else "#F8FAFC"
    private fun strokeHex(): String = if (darkMode) "#262D40" else "#E2E8F0"
    private fun textPrimaryHex(): String = if (darkMode) "#F8FAFC" else "#0F172A"
    private fun textSecondaryHex(): String = if (darkMode) "#94A3B8" else "#475569"

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).roundToInt()
    }

    private fun registerScreenOffReceiver() {
        if (screenOffRegistered) return
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenOffReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(screenOffReceiver, filter)
            }
            screenOffRegistered = true
        }
    }

    private fun unregisterScreenOffReceiver() {
        if (!screenOffRegistered) return
        runCatching { unregisterReceiver(screenOffReceiver) }
        screenOffRegistered = false
    }

    companion object {
        const val EXTRA_INITIAL_TAB = "extra_initial_tab"
        private const val KEY_ACTIVE_PRESET_ID = "active_preset_id"
        private const val KEY_SAVED_PRE_GAMING_PRESET = "gamehub_pre_gaming_preset_id"
        private const val RETURN_TOKEN_TTL_MS = 2_500L

        @Volatile
        private var returnTokenElapsedMs: Long = 0L

        fun stampReturnToken() {
            returnTokenElapsedMs = SystemClock.elapsedRealtime()
        }

        fun clearReturnToken() {
            returnTokenElapsedMs = 0L
        }

        fun consumeValidReturnToken(nowElapsedMs: Long): Boolean {
            val stamped = returnTokenElapsedMs
            returnTokenElapsedMs = 0L
            return stamped > 0L && nowElapsedMs >= stamped && (nowElapsedMs - stamped) <= RETURN_TOKEN_TTL_MS
        }

        fun isGamingPresetActive(context: Context): Boolean {
            val prefs = FloatingVolumeService.openCanonicalPrefs(context)
            return prefs.getString(KEY_ACTIVE_PRESET_ID, "") == GameHubPreferencesLogic.GAMING_PRESET_ID
        }

        fun toggleGamingPreset(context: Context): Boolean {
            if (AppLockManager.isDuressSessionActive()) return false
            val appCtx = context.applicationContext
            val prefs = FloatingVolumeService.openCanonicalPrefs(appCtx)
            val currentActive = prefs.getString(KEY_ACTIVE_PRESET_ID, GameHubPreferencesLogic.FALLBACK_PRESET_ID)
            val savedPrev = prefs.getString(KEY_SAVED_PRE_GAMING_PRESET, GameHubPreferencesLogic.FALLBACK_PRESET_ID)
            val currentlyGaming = currentActive == GameHubPreferencesLogic.GAMING_PRESET_ID
            val next = GameHubPreferencesLogic.toggleGaming(currentActive, savedPrev, currentlyGaming)

            val rawPresets = prefs.getString(FloatingVolumeService.KEY_PRESETS_JSON, null)
            val arr = runCatching {
                if (rawPresets.isNullOrBlank()) JSONArray() else JSONArray(rawPresets)
            }.getOrDefault(JSONArray())

            var targetObj: JSONObject? = null
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optString("id") == next.activePresetId) {
                    targetObj = obj
                    break
                }
            }

            if (next.gamingActive && targetObj == null) {
                targetObj = JSONObject().apply {
                    put("id", GameHubPreferencesLogic.GAMING_PRESET_ID)
                    put("name", "Gaming")
                    put("colorHex", GameHubPreferencesLogic.GAMING_DEFAULT_COLOR_HEX)
                    put("autoDimSeconds", 5)
                    put("hideInFullscreen", false)
                    put("volumeStep", 1)
                    put("handleIconStyle", "bars")
                }
                arr.put(targetObj)
            }

            val nextSeq = prefs.getInt(FloatingVolumeService.KEY_PRESET_APPLY_SEQ, 0) + 1
            val editor = prefs.edit()
                .putString(KEY_ACTIVE_PRESET_ID, next.activePresetId)
                .putString(KEY_SAVED_PRE_GAMING_PRESET, next.savedPreviousPresetId)
                .putString(FloatingVolumeService.KEY_PRESETS_JSON, arr.toString())
                .putBoolean(FloatingVolumeService.KEY_MANUAL_OVERRIDE, false)
                .putInt(FloatingVolumeService.KEY_PRESET_APPLY_SEQ, nextSeq)

            if (targetObj != null) {
                val colorHex = targetObj.optString("colorHex", GameHubPreferencesLogic.GAMING_DEFAULT_COLOR_HEX)
                runCatching { editor.putInt(FloatingVolumeService.KEY_OVERLAY_COLOR, Color.parseColor(colorHex)) }
                val iconStyle = targetObj.optString("handleIconStyle", "")
                if (iconStyle.isNotBlank()) {
                    editor.putString(FloatingVolumeService.KEY_HANDLE_ICON_STYLE, iconStyle)
                }
            } else if (next.gamingActive) {
                editor.putInt(
                    FloatingVolumeService.KEY_OVERLAY_COLOR,
                    Color.parseColor(GameHubPreferencesLogic.GAMING_DEFAULT_COLOR_HEX)
                )
            }
            editor.apply()

            if (FloatingVolumeService.isInstanceRunning) {
                runCatching {
                    appCtx.startService(
                        Intent(appCtx, FloatingVolumeService::class.java).apply {
                            action = FloatingVolumeService.ACTION_REFRESH_APPEARANCE
                        }
                    )
                }
            }
            return next.gamingActive
        }
    }
}
