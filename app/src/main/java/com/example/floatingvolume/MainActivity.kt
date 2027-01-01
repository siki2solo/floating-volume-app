package com.example.floatingvolume

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.app.AppOpsManager
import android.app.Dialog
import android.app.KeyguardManager
import android.app.TimePickerDialog
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs
import com.example.floatingvolume.ui.theme.FerriteThemeTokens
import kotlin.math.max
import kotlin.math.min
import com.example.floatingvolume.gamehub.*
import com.example.floatingvolume.sketch.*

class MainActivity : AppCompatActivity(), SharedPreferences.OnSharedPreferenceChangeListener {

    private lateinit var prefs: SharedPreferences
    private lateinit var audioManager: AudioManager
    private val uiHandler = Handler(Looper.getMainLooper())

    private lateinit var mainRootLayout: LinearLayout
    private lateinit var layoutActivityHeader: LinearLayout
    private lateinit var layoutHeaderInfo: LinearLayout
    private lateinit var tvHeaderStatus: TextView
    private lateinit var layoutGameModePillHit: FrameLayout
    private lateinit var tvGameModePill: TextView
    private lateinit var layoutHeaderEnginePill: LinearLayout
    private lateinit var tvHeaderEnginePill: TextView
    private lateinit var layoutHeaderServiceHit: FrameLayout
    private lateinit var tvHeaderServicePill: TextView
    private lateinit var layoutHeaderSearchHit: FrameLayout
    private lateinit var btnHeaderSearch: ImageButton
    private lateinit var layoutHeaderVoiceLabHit: FrameLayout
    private lateinit var btnHeaderVoiceLab: ImageButton
    private var voiceLabController: VoiceLabController? = null
    private var pendingVoiceModelSafPreset: AsrModelPreset? = null
    private lateinit var layoutSketchHit: FrameLayout
    private lateinit var btnSketch: ImageButton
    private lateinit var layoutGameHubHit: FrameLayout
    private lateinit var btnGameHub: ImageButton
    private lateinit var layoutAppLockHit: FrameLayout
    private lateinit var btnAppLock: ImageButton
    private lateinit var appLockOverlayContainer: FrameLayout
    private lateinit var headerHairlineDivider: View
    private var headerSearchSheet: HeaderSearchSheet? = null
    private var headerOrchestratorListener: AsmModelOrchestrator.StateListener? = null
    private val gameHubOverlayStateListener: () -> Unit = {
        uiHandler.post {
            if (!isFinishing && !isDestroyed) {
                refreshGameHubHeaderUi()
            }
        }
    }
    private var appLockManager: AppLockManager? = null
    private var lockSettingsSheet: LockSettingsSheet? = null
    private var lastSkinnedDarkTheme: Boolean? = null
    private var activeLockGateHandle: LockPromptViews.LockGateHandle? = null
    private var pendingUnlockAction: (() -> Unit)? = null
    private var duressDecoyOverlay: FrameLayout? = null
    private var lockGatePurposeSettings: Boolean = false
    private var screenOffReceiverRegistered: Boolean = false
    private var biometricCancelSignal: CancellationSignal? = null
    private val appLockScreenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                GameHubActivity.clearReturnToken()
                SketchMiniActivity.clearReturnToken()
                appLockManager?.handleScreenOff()
                DeviceAppLockOverlay.clearAuthYieldLease()
                applyFlagSecurePolicy()
                if (appLockManager?.isAppLocked == true) {
                    showSelfLockGate(forSettings = false)
                } else {
                    applyDuressDecoyUiState()
                }
            }
        }
    }

    private lateinit var slideViewport: FrameLayout
    private lateinit var slideHome: ScrollView
    private lateinit var slideChat: LinearLayout
    private lateinit var slideModels: LinearLayout
    private lateinit var layoutStorageSubTabs: LinearLayout
    private lateinit var btnStorageModels: Button
    private lateinit var btnStorageSystemTools: Button
    private lateinit var btnStorageZArchiver: Button
    private lateinit var scrollStorageModels: ScrollView
    private lateinit var scrollStorageSystemTools: ScrollView
    private lateinit var scrollStorageZArchiver: ScrollView
    private lateinit var modelsHostContainer: LinearLayout
    private lateinit var systemToolsHostContainer: LinearLayout
    private lateinit var zArchiverHostContainer: LinearLayout
    private var storageSubTabIndex: Int = 0
    private lateinit var slideCustomize: LinearLayout
    private lateinit var btnCustomizeHandle: Button
    private lateinit var btnCustomizeOrbs: Button
    private lateinit var btnCustomizePanel: Button
    private lateinit var customizeSubHandle: ScrollView
    private lateinit var customizeSubOrbs: ScrollView
    private lateinit var customizeSubPanel: ScrollView
    private var customizeSubTabIndex: Int = 0
    private lateinit var slideMore: LinearLayout
    private lateinit var tabStorageHubContainer: LinearLayout
    private lateinit var btnMoreSettings: Button
    private lateinit var btnMorePermissions: Button
    private lateinit var slideSettings: ScrollView
    private lateinit var slidePermissions: ScrollView
    private var moreSubTabIndex: Int = 0
    private var asmPanelController: AsmChatPanelController? = null
    private var appStorageManagerController: AppStorageManagerController? = null
    private var storageHubController: StorageHubController? = null
    private var systemToolsController: SystemToolsController? = null
    private var zArchiverController: ZArchiverController? = null
    private var homeDashboardController: HomeDashboardController? = null
    private var guidedSetupController: GuidedSetupSheetController? = null
    private var customizeTabController: CustomizeTabController? = null
    private var moreTabController: MoreTabController? = null
    private var androidToolboxController: AndroidToolboxController? = null
    private var dataExportHubController: DataExportHubController? = null
    private val tabInitialized = BooleanArray(5)
    private var deferredExportModelManager: LocalModelManager? = null
    private var skipNextAutoRelockOnce: Boolean = false

    // Thumb-zone bottom sheet host state (Safeguard #2: safe re-parenting)
    private var activeSheetDialog: Dialog? = null
    private var activeSheetContentView: View? = null
    private var activeSheetOriginalParent: ViewGroup? = null
    private var activeSheetOriginalIndex: Int = -1

    // Progressive disclosure drill-down rows, live scents & hidden sheet content hosts
    private lateinit var rowSheetBtRules: LinearLayout
    private lateinit var tvScentBtRules: TextView
    private lateinit var sheetContentBtRules: LinearLayout
    private lateinit var rowSheetAppExclusionsFromHandle: LinearLayout
    private lateinit var tvScentAppExclusionsHandle: TextView
    private lateinit var rowSheetAdvHandle: LinearLayout
    private lateinit var tvScentAdvHandle: TextView
    private lateinit var sheetContentAdvHandle: LinearLayout
    private lateinit var rowSheetAdvOrbs: LinearLayout
    private lateinit var tvScentAdvOrbs: TextView
    private lateinit var sheetContentAdvOrbs: LinearLayout
    private lateinit var rowSheetEq: LinearLayout
    private lateinit var tvScentEq: TextView
    private lateinit var sheetContentEq: LinearLayout
    private lateinit var rowSheetClipboardVault: LinearLayout
    private lateinit var tvScentClipboard: TextView
    private lateinit var sheetContentClipboard: LinearLayout
    private lateinit var rowSheetAssistiveMenu: LinearLayout
    private lateinit var tvScentAssistive: TextView
    private lateinit var sheetContentAssistive: LinearLayout
    private lateinit var rowSheetPerAppRules: LinearLayout
    private lateinit var tvScentPerAppRules: TextView
    private lateinit var sheetContentPerAppRules: LinearLayout
    private lateinit var rowSheetBackupRestore: LinearLayout
    private lateinit var tvScentBackup: TextView
    private lateinit var sheetContentBackup: LinearLayout
    private lateinit var btnResetAllDefaults: Button
    private lateinit var tvRedValue: TextView
    private lateinit var tvGreenValue: TextView
    private lateinit var tvBlueValue: TextView

    private lateinit var bottomNavBar: LinearLayout
    private lateinit var tabHome: LinearLayout
    private lateinit var tabChat: LinearLayout
    private lateinit var tabModels: LinearLayout
    private lateinit var tabCustomize: LinearLayout
    private lateinit var tabMore: LinearLayout
    private lateinit var tabIndicatorHome: View
    private lateinit var tabIndicatorChat: View
    private lateinit var tabIndicatorModels: View
    private lateinit var tabIndicatorCustomize: View
    private lateinit var tabIndicatorMore: View
    private lateinit var ivTabHome: ImageView
    private lateinit var ivTabChat: ImageView
    private lateinit var ivTabModels: ImageView
    private lateinit var ivTabCustomize: ImageView
    private lateinit var ivTabMore: ImageView
    private lateinit var tvTabHome: TextView
    private lateinit var tvTabChat: TextView
    private lateinit var tvTabModels: TextView
    private lateinit var tvTabCustomize: TextView
    private lateinit var tvTabMore: TextView
    private lateinit var viewPermDot: View

    private lateinit var tvHomeServiceHint: TextView
    private lateinit var cardHomeAccessibilityTip: LinearLayout
    private lateinit var tvHomeAccessibilityTipTitle: TextView
    private lateinit var tvHomeAccessibilityTipBody: TextView
    private lateinit var btnHomeEnableAccessibility: Button
    private lateinit var tvPermissionStatus: TextView
    private lateinit var tvAutostartStatus: TextView
    private lateinit var tvWriteSettingsStatus: TextView
    private lateinit var tvUsageAccessStatus: TextView
    private lateinit var tvAccessibilityStatus: TextView
    private lateinit var tvAccessibilityHealthDetail: TextView
    private lateinit var btnOverlayPermission: Button
    private lateinit var btnAutostartPermission: Button
    private lateinit var btnWriteSettingsPermission: Button
    private lateinit var btnUsageAccessPermission: Button
    private lateinit var btnAccessibilityPermission: Button
    private lateinit var btnOpenAppInfoRestricted: Button
    private lateinit var btnAccessibilityBatteryFix: Button
    private lateinit var tvMicPermissionStatus: TextView
    private lateinit var btnMicPermission: Button
    private lateinit var tvCameraPermissionStatus: TextView
    private lateinit var btnCameraPermission: Button
    private lateinit var tvBtPermissionStatus: TextView
    private lateinit var btnBtPermission: Button
    private lateinit var btnToggleOemTips: Button
    private lateinit var layoutOemTipsBody: LinearLayout
    private var oemTipsExpanded: Boolean = false
    private var pendingCameraOcrLaunch: Boolean = false
    private lateinit var btnStartService: Button
    private lateinit var btnStopService: Button

    private lateinit var btnEditPresets: Button
    private lateinit var layoutPresetStatusRow: LinearLayout
    private lateinit var tvActiveRuleStatus: TextView
    private lateinit var tvPresetSyncBadge: TextView
    private lateinit var layoutPresetManage: LinearLayout
    private lateinit var tvEditingPresetLabel: TextView
    private lateinit var btnSaveCurrentToPreset: Button
    private lateinit var btnDeletePresetInline: Button
    private lateinit var etEditPresetName: EditText
    private lateinit var spinnerEditPresetSingleTap: Spinner
    private lateinit var spinnerEditPresetIcon: Spinner
    private lateinit var etEditPresetOpacity: EditText
    private lateinit var etEditPresetMaxCap: EditText
    private lateinit var btnEditPresetColor: Button
    private lateinit var etNewPresetName: EditText
    private lateinit var btnAddPresetInline: Button
    private lateinit var presetContainer: LinearLayout
    private lateinit var btnResetPresets: Button
    private lateinit var btnExportBackup: Button
    private lateinit var btnImportBackup: Button
    private lateinit var tvBackupRollbackStatus: TextView
    private lateinit var btnUndoBackupRestore: Button

    private lateinit var tvCurrentAudioRoute: TextView
    private lateinit var btnDeviceOff: Button
    private lateinit var btnDeviceAuto: Button
    private lateinit var btnDeviceToast: Button
    private lateinit var layoutDevicePresets: LinearLayout
    private lateinit var spinnerHeadphonePreset: Spinner
    private lateinit var spinnerSpeakerPreset: Spinner
    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchBtDeviceRules: Switch
    private lateinit var btnAddBtDeviceRule: Button
    private lateinit var btDeviceRulesContainer: LinearLayout

    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchSwipeScrub: Switch

    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchSingleTapSlider: Switch

    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchSmoothFade: Switch

    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchHideFullscreen: Switch

    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchPauseProtectedApps: Switch

    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchHoldRepeat: Switch

    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchAutoBoot: Switch

    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchLockPosition: Switch

    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchEdgeSnap: Switch

    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchAccidentalVolumeGuard: Switch

    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchRotateToast: Switch

    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchOledPixelShift: Switch

    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchAvoidSafeZones: Switch

    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchBrightnessHandle: Switch

    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchBrightnessInSlider: Switch

    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchQuietHours: Switch

    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchDndSync: Switch

    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchPerAppRules: Switch

    private lateinit var btnBrightLeft: Button
    private lateinit var btnBrightRight: Button
    private lateinit var seekBarBrightnessWidth: SeekBar
    private lateinit var tvBrightnessWidthValue: TextView
    private lateinit var seekBarBrightnessHeight: SeekBar
    private lateinit var tvBrightnessHeightValue: TextView

    private lateinit var spinnerGestureDoubleTap: Spinner
    private lateinit var spinnerGestureTripleTap: Spinner
    private lateinit var spinnerGestureInwardFlick: Spinner
    private lateinit var spinnerGestureLockedLongPress: Spinner
    private lateinit var spinnerGestureSwipeUpDiagonal: Spinner
    private lateinit var spinnerGestureSwipeDownDiagonal: Spinner

    private lateinit var btnSkinAndroid14: Button
    private lateinit var btnSkinIos: Button
    private lateinit var btnSkinMiui: Button
    private lateinit var btnSkinOneUi: Button
    private lateinit var btnSkinWave: Button
    private lateinit var btnSkinLiquidGlass: Button
    private lateinit var btnSkinNothingDot: Button
    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchShowAllStreamsInPanel: Switch
    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchSmartShotEnabled: Switch
    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchOrbAutoFade: Switch
    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchAiAutoReadScreen: Switch
    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchAiAllowAutomation: Switch
    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchAiAutoSpeak: Switch
    private lateinit var tvSlimeEvolutionSummary: TextView
    private lateinit var progressSlimeEvolution: ProgressBar
    private lateinit var btnSlimeFormPlayful: Button
    private lateinit var btnSlimeFormUtility: Button
    private lateinit var btnSlimeFormAnime: Button
    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchSlimePokeQuips: Switch
    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchSlimeUnlockAll: Switch
    private lateinit var slimeEvolutionManager: SlimeEvolutionManager
    private lateinit var btnOrbProviderLens: Button
    private lateinit var btnOrbProviderOffline: Button
    private lateinit var btnToggleGoogleLensFallback: Button
    private lateinit var layoutGoogleLensFallbackBody: LinearLayout
    private lateinit var tvAiGoogleSessionStatus: TextView
    private lateinit var btnAiGoogleSignIn: Button
    private lateinit var btnAiGoogleClearSession: Button
    private lateinit var tvAiActiveModelStatus: TextView
    private lateinit var btnOpenModelsFromOrb: Button
    private lateinit var localModelManager: LocalModelManager
    private val aiSearchProviderIds = listOf(
        LocalAiAgentController.PROVIDER_GOOGLE_LENS,
        LocalAiAgentController.PROVIDER_OFFLINE_ONLY
    )
    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchShotMagnifier: Switch
    private lateinit var tvOrbSizeValue: TextView
    private lateinit var seekBarOrbSize: SeekBar
    private lateinit var tvOrbOpacityValue: TextView
    private lateinit var seekBarOrbOpacity: SeekBar
    private lateinit var btnAgentCatOrbs: Button
    private lateinit var btnAgentCatPersonality: Button
    private lateinit var layoutOrbSkinsRow: LinearLayout
    private lateinit var layoutPersonalitySkinsRow: LinearLayout
    private lateinit var btnOrbSkinSlime: Button
    private lateinit var btnOrbSkinClassic: Button
    private lateinit var btnOrbSkinCyber: Button
    private lateinit var btnOrbSkinPlasma: Button
    private lateinit var btnOrbColorModeSingle: Button
    private lateinit var btnOrbColorModeRgb: Button
    private lateinit var viewOrbColorPreview: View
    private lateinit var tvOrbColorHexValue: TextView
    private lateinit var btnOrbColorSky: Button
    private lateinit var btnOrbColorViolet: Button
    private lateinit var btnOrbColorEmerald: Button
    private lateinit var btnOrbColorRose: Button
    private lateinit var btnOrbColorAmber: Button
    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchOrbAnimAwake: Switch
    private lateinit var btnOrbReactCalm: Button
    private lateinit var btnOrbReactBalanced: Button
    private lateinit var btnOrbReactLively: Button
    private lateinit var btnOrbFade2m: Button
    private lateinit var btnOrbFade5m: Button
    private lateinit var btnOrbFade10m: Button
    private lateinit var btnOrbShrink5: Button
    private lateinit var btnOrbShrink10: Button
    private lateinit var btnOrbShrink15: Button
    private lateinit var btnOrbTapDock: Button
    private lateinit var btnOrbTapCircle: Button
    private lateinit var btnOrbTapCard: Button
    private var lastOrbSubSkin: String = LocalAiAgentController.SKIN_CLASSIC
    private val aiOrbSkinIds = listOf(
        LocalAiAgentController.SKIN_SLIME,
        LocalAiAgentController.SKIN_CLASSIC,
        LocalAiAgentController.SKIN_CYBER_RING,
        LocalAiAgentController.SKIN_PLASMA
    )
    private val aiOrbColorModeIds = listOf(
        LocalAiAgentController.COLOR_MODE_SINGLE,
        LocalAiAgentController.COLOR_MODE_RGB
    )
    private val aiOrbReactivityIds = listOf(
        LocalAiAgentController.REACTIVITY_CALM,
        LocalAiAgentController.REACTIVITY_BALANCED,
        LocalAiAgentController.REACTIVITY_LIVELY
    )
    private val aiOrbTapModeIds = listOf(
        LocalAiAgentController.TAP_MODE_TOOL_DOCK,
        LocalAiAgentController.TAP_MODE_CIRCLE_SEARCH,
        LocalAiAgentController.TAP_MODE_CHAT_CARD
    )
    private lateinit var btnShotModeRect: Button
    private lateinit var btnShotModeOval: Button
    private lateinit var btnShotModeLasso: Button
    private lateinit var btnShotModePolygon: Button
    private lateinit var btnShotModeMulti: Button
    private lateinit var tvShotBorderWidthValue: TextView
    private lateinit var seekBarShotBorderWidth: SeekBar
    private lateinit var tvShotCornerRadiusValue: TextView
    private lateinit var seekBarShotCornerRadius: SeekBar
    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchShotSolidBg: Switch
    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchShotKeepProjectionAlive: Switch
    private lateinit var btnShotTimeout5: Button
    private lateinit var btnShotTimeout10: Button
    private lateinit var btnShotTimeout15: Button
    private lateinit var btnShotTimeout30: Button
    private lateinit var tvShotSessionStatus: TextView
    private lateinit var btnStopCaptureSession: Button
    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchExtraDim: Switch
    private lateinit var tvExtraDimOpacityValue: TextView
    private lateinit var seekBarExtraDimOpacity: SeekBar
    private lateinit var tvExtraDimWarmthValue: TextView
    private lateinit var seekBarExtraDimWarmth: SeekBar
    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchEqEnabled: Switch
    private lateinit var tvEqPresetSummary: TextView
    private lateinit var tvEqBassValue: TextView
    private lateinit var seekBarEqBassBoost: SeekBar
    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchClipboardVaultEnabled: Switch
    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchEdgeGestures: Switch
    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchAssistiveMenu: Switch
    private lateinit var tvAssistiveSummary: TextView
    private lateinit var btnConfigureAssistiveActions: Button
    private lateinit var btnSleep15: Button
    private lateinit var btnSleep30: Button
    private lateinit var btnSleep45: Button
    private lateinit var btnSleep60: Button
    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private lateinit var switchSleepTimerFade: Switch

    private lateinit var btnQuietStartTime: Button
    private lateinit var btnQuietEndTime: Button
    private lateinit var spinnerQuietPreset: Spinner
    private lateinit var spinnerDndPreset: Spinner
    private lateinit var btnAddPerAppRule: Button
    private lateinit var perAppRulesContainer: LinearLayout

    private lateinit var btnDisplayMinimal: Button
    private lateinit var btnDisplayBadge: Button
    private lateinit var btnStreamMusic: Button
    private lateinit var btnStreamRing: Button
    private lateinit var btnStreamAlarm: Button
    private lateinit var btnStreamVoice: Button
    private lateinit var btnStep1: Button
    private lateinit var btnStep2: Button
    private lateinit var btnStep3: Button
    private lateinit var btnStep5: Button
    private lateinit var btnHapticOff: Button
    private lateinit var btnHapticLight: Button
    private lateinit var btnHapticMedium: Button
    private lateinit var btnHapticStrong: Button
    private lateinit var btnTapStepVolume: Button
    private lateinit var btnTapOpenPanel: Button
    private lateinit var btnIconArrows: Button
    private lateinit var btnIconSpeaker: Button
    private lateinit var btnIconBars: Button
    private lateinit var btnIconDot: Button
    private lateinit var btnIconNone: Button
    private lateinit var btnDimOff: Button
    private lateinit var btnDim3s: Button
    private lateinit var btnDim5s: Button
    private lateinit var btnDim10s: Button
    private lateinit var seekBarMaxLimit: SeekBar
    private lateinit var tvMaxLimitValue: TextView
    private lateinit var seekBarWidth: SeekBar
    private lateinit var seekBarHeight: SeekBar
    private lateinit var seekBarTransparency: SeekBar
    private lateinit var seekBarDimOpacity: SeekBar
    private lateinit var tvWidthValue: TextView
    private lateinit var tvHeightValue: TextView
    private lateinit var tvTransparencyValue: TextView
    private lateinit var tvDimOpacityValue: TextView

    private lateinit var viewColorPreview: View
    private lateinit var tvColorHex: TextView
    private lateinit var seekBarRed: SeekBar
    private lateinit var seekBarGreen: SeekBar
    private lateinit var seekBarBlue: SeekBar

    private lateinit var tvCurrentOrientation: TextView
    private lateinit var btnTargetPortrait: Button
    private lateinit var btnTargetLandscape: Button
    private var orientTargetLandscape = false
    private lateinit var previewScreenFrame: FrameLayout
    private lateinit var previewSafeZoneBox: View
    private lateinit var previewBrightnessDot: View
    private lateinit var previewDot: View
    private lateinit var tvPreviewHint: TextView
    private lateinit var tvPosXLabel: TextView
    private lateinit var tvPosYLabel: TextView
    private lateinit var btnSideLeft: Button
    private lateinit var btnSideRight: Button
    private var dockedSideLeft = false
    private lateinit var seekBarPosY: SeekBar
    private lateinit var tvSavedPositions: TextView

    private var safeInsetLeft = 0
    private var safeInsetTop = 0
    private var safeInsetRight = 0
    private var safeInsetBottom = 0

    private var currentSlideIndex = 0
    private var presetEditorExpanded = false
    private var selectedEditPresetId: String? = null
    private var syncingInlinePresetEditor = false
    private var presetIdsCache = mutableListOf<String>()
    private var updatingColorSliders = false
    private var updatingPositionSliders = false
    private var syncingViews = false
    private var syncGeneration = 0
    private var suppressPrefReload = false
    private var lastSpinnerPresetSignature = ""

    private val inlineSingleTapIds = listOf(
        FloatingVolumeService.SINGLE_TAP_STEP,
        FloatingVolumeService.SINGLE_TAP_OPEN_PANEL
    )
    private val inlineSingleTapLabels = listOf("Tap: Step Volume", "Tap: Open Panel")

    private val inlineIconIds = listOf(
        FloatingVolumeService.ICON_STYLE_ARROWS,
        FloatingVolumeService.ICON_STYLE_SPEAKER,
        FloatingVolumeService.ICON_STYLE_BARS,
        FloatingVolumeService.ICON_STYLE_DOT,
        FloatingVolumeService.ICON_STYLE_NONE
    )
    private val inlineIconLabels = listOf("Arrows", "Speaker", "Bars", "Dot", "Minimal")

    private val gestureActionIds = listOf(
        FloatingVolumeService.ACTION_ID_MUTE,
        FloatingVolumeService.ACTION_ID_PLAY_PAUSE,
        FloatingVolumeService.ACTION_ID_NEXT_TRACK,
        FloatingVolumeService.ACTION_ID_PREV_TRACK,
        FloatingVolumeService.ACTION_ID_MINI_SLIDER,
        FloatingVolumeService.ACTION_ID_TOGGLE_LOCK,
        FloatingVolumeService.ACTION_ID_TOGGLE_BRIGHTNESS,
        FloatingVolumeService.ACTION_ID_ASSISTIVE_MENU,
        FloatingVolumeService.ACTION_ID_FLASHLIGHT,
        FloatingVolumeService.ACTION_ID_TOGGLE_EXTRA_DIM,
        FloatingVolumeService.ACTION_ID_BACK,
        FloatingVolumeService.ACTION_ID_HOME,
        FloatingVolumeService.ACTION_ID_RECENTS,
        FloatingVolumeService.ACTION_ID_SPLIT_SCREEN,
        FloatingVolumeService.ACTION_ID_LOCK_SCREEN,
        FloatingVolumeService.ACTION_ID_SCREENSHOT,
        FloatingVolumeService.ACTION_ID_SMART_SCREENSHOT,
        FloatingVolumeService.ACTION_ID_NONE
    )
    private val gestureActionLabels = listOf(
        "Mute / Unmute Stream",
        "Play / Pause Media",
        "Next Track",
        "Previous Track",
        "Toggle Mini Slider",
        "Lock / Unlock Position",
        "Toggle Brightness Handle",
        "Open Assistive Touch Menu",
        "Toggle Flashlight Torch",
        "Toggle Extra Dim Filter",
        "System Back (Accessibility)",
        "System Home (Accessibility)",
        "Recent Apps (Accessibility)",
        "Split Screen (Accessibility)",
        "Lock Screen (Accessibility)",
        "Take Screenshot (Accessibility)",
        "Smart Shape Screenshot",
        "Disabled (None)"
    )

    private val smartShotModeIds = listOf(
        SmartScreenshotController.MODE_RECT,
        SmartScreenshotController.MODE_OVAL,
        SmartScreenshotController.MODE_LASSO,
        SmartScreenshotController.MODE_POLYGON,
        SmartScreenshotController.MODE_MULTI
    )
    private val projectionTimeoutMins = listOf(5, 10, 15, 30)

    private val assistiveCatalogIds = listOf(
        "flashlight",
        "lock_screen",
        "smart_screenshot",
        "screenshot",
        "back",
        "home",
        "recents",
        "rotate_toggle",
        "mute"
    )
    private val assistiveCatalogLabels = listOf(
        "Flashlight Torch",
        "Lock Screen",
        "Smart Shape Screenshot",
        "Take Screenshot",
        "System Back",
        "System Home",
        "Recent Apps",
        "Auto-Rotate Toggle",
        "Mute Active Stream"
    )

    private var swipeStartX = 0f
    private var swipeStartY = 0f
    private var swipeEligible = false
    private var swipeLockedAxis = 0 // 0 = undecided, 1 = horizontal slide swipe, 2 = vertical scroll
    private var touchSlopPx = 24

    private val audioRouteCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            uiHandler.postDelayed({
                updateAudioRouteBadge()
                updatePresetPriorityStatusRow()
            }, 150L)
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            uiHandler.postDelayed({
                updateAudioRouteBadge()
                updatePresetPriorityStatusRow()
            }, 150L)
        }
    }

    private val overlayPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        updatePermissionUi()
        if (Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Overlay permission granted", Toast.LENGTH_SHORT).show()
        }
    }

    private val autostartPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        updatePermissionUi()
    }

    private val writeSettingsPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        updatePermissionUi()
    }

    private val usageAccessPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        updatePermissionUi()
    }

    private val accessibilityPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        updatePermissionUi()
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!Settings.canDrawOverlays(this)) return@registerForActivityResult
        if (!granted) {
            Toast.makeText(this, "Service started (notification permission denied)", Toast.LENGTH_SHORT).show()
        }
        launchFloatingService()
    }

    private val exportBackupLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            writeBackupToUri(uri)
        }
    }

    private val backupIoExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "FerriteBackupIo").apply { isDaemon = true }
    }
    private val activeBackupDialogs = java.util.concurrent.CopyOnWriteArrayList<Dialog>()
    private var pendingExportPassphrase: String? = null
    private var pendingExportSections: Set<EncryptedBackupCodec.BackupSection> = EncryptedBackupCodec.BackupSection.values().toSet()

    private val importBackupLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            readBackupFromUri(uri)
        }
    }

    private val dataExportSafLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uri = if (result.resultCode == RESULT_OK) result.data?.data else null
        if (uri != null) {
            dataExportHubController?.handleCreateDocumentResult(uri)
        } else {
            dataExportHubController?.handleCreateDocumentCanceled()
        }
    }

    private val pickInstallPackageLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            systemToolsController?.handlePackageDocumentUri(uri)
        }
    }

    private val pickZArchiveTreeLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            zArchiverController?.handleTreeUriSelected(treeUri)
        }
    }

    private val pickZArchiveDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            zArchiverController?.handleSingleFileUriSelected(uri)
        }
    }

    private val createZArchiveOutputLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val uri = if (result.resultCode == RESULT_OK) result.data?.data else null
        zArchiverController?.handleCreateArchiveUriResult(uri)
    }

    private val pickByomGgufLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            asmPanelController?.handleByomGgufUri(uri)
        }
    }

    private val pickRagTxtLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            asmPanelController?.handleRagTxtUri(uri)
        }
    }

    private val pickGalleryOcrLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            asmPanelController?.handleOcrImageUri(uri)
        }
    }

    private val captureCameraOcrLauncher = registerForActivityResult(
        ActivityResultContracts.TakePicturePreview()
    ) { bitmap ->
        if (bitmap != null) {
            asmPanelController?.handleOcrBitmap(bitmap)
        }
    }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        updatePermissionUi()
        val launchOcr = pendingCameraOcrLaunch
        pendingCameraOcrLaunch = false
        if (granted) {
            if (launchOcr) {
                captureCameraOcrLauncher.launch(null)
            } else {
                Toast.makeText(this, "Camera permission granted", Toast.LENGTH_SHORT).show()
            }
        } else {
            Toast.makeText(this, "Camera permission denied", Toast.LENGTH_SHORT).show()
        }
    }

    private val voiceLabAudioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        voiceLabController?.onRecordAudioPermissionResult(granted)
    }

    private val pickVoiceModelSafLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val preset = pendingVoiceModelSafPreset
        pendingVoiceModelSafPreset = null
        if (uri != null && preset != null) {
            storageHubController?.handleVoiceModelSafUri(preset, uri)
        }
    }

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        updatePermissionUi()
        Toast.makeText(
            this,
            if (granted) "Offline Voice Mic permission granted" else "Microphone permission denied",
            Toast.LENGTH_SHORT
        ).show()
    }

    private val btPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        updatePermissionUi()
        Toast.makeText(
            this,
            if (granted) "Bluetooth Connect permission granted" else "Bluetooth permission denied",
            Toast.LENGTH_SHORT
        ).show()
    }

    private val deviceCredentialLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            if (appLockManager?.unlockViaDeviceCredential() == true) {
                val action = pendingUnlockAction
                pendingUnlockAction = null
                dismissSelfLockGate()
                action?.invoke()
            }
        } else {
            activeLockGateHandle?.showError("Device verification cancelled")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        prefs = FloatingVolumeService.openCanonicalPrefs(this)
        val useDark = true
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES)

        super.onCreate(savedInstanceState)
        NoBackupSecretStore.init(this)
        setContentView(R.layout.activity_main)
        window.decorView.setBackgroundColor(FerriteThemeTokens.BG_CANVAS)
        applySystemBarTheme(useDark)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        touchSlopPx = ViewConfiguration.get(this).scaledTouchSlop

        val rawRestoredSlide = savedInstanceState?.getInt(STATE_SLIDE_INDEX, 0) ?: 0
        val restoredSlide = if (rawRestoredSlide == 5) 2 else rawRestoredSlide.coerceIn(0, 4)
        storageSubTabIndex = (
            savedInstanceState?.getInt(STATE_STORAGE_SUB_TAB, -1)?.takeIf { it in 0..3 }
                ?: prefs.getInt(KEY_STORAGE_SUB_TAB, 0)
            ).coerceIn(0, 3)
        customizeSubTabIndex = savedInstanceState?.getInt(STATE_CUSTOMIZE_SUB_TAB, 0) ?: 0
        moreSubTabIndex = savedInstanceState?.getInt(STATE_MORE_SUB_TAB, 0) ?: 0
        presetEditorExpanded = savedInstanceState?.getBoolean(STATE_EDITOR_EXPANDED, false) ?: false
        selectedEditPresetId = savedInstanceState?.getString(STATE_EDIT_PRESET_ID)

        bindViews()
        setupRootWindowInsets()
        updateLandscapeChromeCompactness()
        layoutPresetManage.visibility = if (presetEditorExpanded) View.VISIBLE else View.GONE
        setupGestureSpinnerAdapters()
        ensureDefaultPositionsExist()
        ensurePresetsExist()
        applyThemeAwareButtonSkins()
        loadSavedSettingsIntoViews()
        setupListeners()
        attachV57Controllers()
        val mgr = AppLockManager.getInstance(this)
        appLockManager = mgr
        lockSettingsSheet = LockSettingsSheet(
            activity = this,
            manager = mgr,
            isDarkThemeProvider = { isDarkModeActive() },
            onPolicyChanged = {
                applyFlagSecurePolicy()
                refreshAppLockBadge()
                applyDuressDecoyUiState()
            }
        )
        lockSettingsSheet?.setScreenshotProtection(appLockManager?.shouldUseFlagSecure() == true)
        registerDynamicScreenOffReceiver()
        applyFlagSecurePolicy()
        refreshAppLockBadge()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val selfLockVisible = appLockOverlayContainer.visibility == View.VISIBLE
                val hasLockSheet = lockSettingsSheet?.isShowing() == true
                val hasFilesUtilitySheet = zArchiverController?.hasOpenUtilitySheet() == true
                val filesConsumed = currentSlideIndex == 2 && storageSubTabIndex == 2 && !hasFilesUtilitySheet && (zArchiverController?.hasBackStackOrSelection() == true)
                when (
                    resolveBackPressStep(
                        selfLockVisible = selfLockVisible,
                        lockSettingsOpen = hasLockSheet,
                        filesUtilitySheetOpen = hasFilesUtilitySheet,
                        activeTabConsumesBack = filesConsumed,
                        currentSlideIndex = currentSlideIndex
                    )
                ) {
                    BackPressStep.CONSUME_SELF_LOCK -> {
                        if (lockGatePurposeSettings) {
                            dismissSelfLockGate()
                        } else {
                            moveTaskToBack(true)
                        }
                    }
                    BackPressStep.DISMISS_LOCK_SETTINGS -> lockSettingsSheet?.dismiss()
                    BackPressStep.DISMISS_FILES_UTILITY -> zArchiverController?.dismissOpenUtilitySheet()
                    BackPressStep.HANDLE_ACTIVE_TAB -> zArchiverController?.handleBackPress()
                    BackPressStep.RETURN_HOME -> selectSlide(0, animate = true)
                    BackPressStep.EXIT_ACTIVITY -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
            }
        })
        val orchListener = object : AsmModelOrchestrator.StateListener {
            override fun onRuntimeStateChanged(snapshot: AsmRuntimeSnapshot) {
                uiHandler.post {
                    if (!isFinishing && !isDestroyed) {
                        refreshHeaderTelemetry(snapshot)
                    }
                }
            }
        }
        headerOrchestratorListener = orchListener
        AsmModelOrchestrator.getInstance(this).addListener(orchListener)
        CrosshairOverlayController.addStateListener(gameHubOverlayStateListener)
        refreshHeaderTelemetry()
        refreshGameHubHeaderUi()
        ensureTabInitialized(restoredSlide)
        selectSlide(restoredSlide, animate = false)
        updatePermissionUi()
        updateServiceButtonsUi()
        updateAudioRouteBadge()
        handleShortcutIntent(intent)
        if (appLockManager?.isAppLocked == true) {
            showSelfLockGate(forSettings = false)
        }
        window.decorView.post {
            if (ExperienceTierManager.shouldPrewarmTab(prefs, 2)) runCatching { ensureTabInitialized(2) }
            if (ExperienceTierManager.shouldPrewarmTab(prefs, 3)) runCatching { ensureTabInitialized(3) }
            if (ExperienceTierManager.shouldPrewarmTab(prefs, 4)) runCatching { ensureTabInitialized(4) }
            if (appLockManager?.isAppLocked != true) {
                runCatching { guidedSetupController?.maybeShowOnFirstRun() }
            }
            if (AppLockManager.isDuressSessionActive()) {
                DynamicShortcutCompat.clearForDuress(this)
            } else {
                DynamicShortcutCompat.syncShortcuts(this, prefs)
            }
        }
    }

    private fun attachV57Controllers() {
        guidedSetupController = GuidedSetupSheetController(
            activity = this,
            prefs = prefs,
            isDarkThemeProvider = { isDarkModeActive() },
            isAccessibilityEnabled = { isAccessibilityServiceEnabled() },
            onFixOverlay = { requestOverlayPermissionIfNeeded() },
            onFixNotifications = { requestNotificationPermissionSmart() },
            onFixBatteryOpt = { requestDirectBatteryOptimization() },
            onFixWriteSettings = { requestWriteSettingsPermissionIfNeeded() },
            onFixAccessibility = { requestAccessibilityPermission() },
            onStartAndTestFloatingControl = { restartFloatingService(openTestPanel = true) },
            onPreviewPlacement = {
                PlacementPreviewSheet.showPlacementPreview(
                    activity = this,
                    prefs = prefs,
                    isDark = isDarkModeActive(),
                    safeTopPx = safeInsetTop,
                    safeBottomPx = safeInsetBottom
                ) {
                    performFullSettingsResync()
                }
            }
        )

        homeDashboardController = HomeDashboardController(
            activity = this,
            prefs = prefs,
            slimeEvolutionManager = slimeEvolutionManager,
            isAccessibilityEnabled = { isAccessibilityServiceEnabled() },
            onEnsureServiceStarted = { restartFloatingService(openTestPanel = false) },
            onRequestOverlayPermission = { requestOverlayPermissionIfNeeded() },
            onOpenAccessibilitySettings = { requestAccessibilityPermission() },
            onOpenCustomizeOrbs = {
                selectSlide(3)
                selectCustomizeSubTab(1)
            },
            onOpenChatTab = { selectSlide(1) },
            onOpenModelsTab = { selectSlide(2) },
            onOpenEqSheet = {
                openSectionBottomSheet(
                    title = "5-Band Equalizer & Bass Boost",
                    subtitle = "Lazy hardware EQ activated only when opened or triggered",
                    contentView = sheetContentEq
                )
            },
            onOpenAppExclusionsSheet = {
                openSectionBottomSheet(
                    title = "App Exclusions & Per-App Rules",
                    subtitle = "Auto-hide overlay or switch presets per foreground app",
                    contentView = sheetContentPerAppRules
                )
            },
            onPresetOrSettingsChanged = {
                loadSavedSettingsIntoViews()
                updatePresetPriorityStatusRow()
                refreshAllSegmentedPills()
                refreshDrillDownScents()
            },
            onOpenGuidedSetup = { guidedSetupController?.showSetupSheet(isFirstRun = false) },
            onTestFloatingControl = { restartFloatingService(openTestPanel = true) },
            onFixBatteryOpt = { requestDirectBatteryOptimization() },
            onFixNotifications = { requestNotificationPermissionSmart() },
            onUndoVolumeChange = { triggerQuickUndoVolume() }
        ).also { it.attach() }

        tabInitialized[0] = true
        tabInitialized[1] = true
        // Non-active tabs (2 = Storage/Files, 3 = Customize, 4 = More) initialize lazily
        // via ensureTabInitialized(index) on first visit or post-frame idle.
    }

    private fun ensureTabInitialized(index: Int) {
        val safeIdx = index.coerceIn(0, 4)
        if (tabInitialized[safeIdx]) return
        if (isFinishing || isDestroyed) return
        when (safeIdx) {
            2 -> {
                val exportModelManager = deferredExportModelManager ?: LocalModelManager(this, prefs).also {
                    deferredExportModelManager = it
                }
                if (systemToolsController == null) {
                    systemToolsController = SystemToolsController(
                        activity = this,
                        hostContainer = systemToolsHostContainer,
                        isDarkThemeProvider = { isDarkModeActive() },
                        onPickPackageDocument = {
                            pickInstallPackageLauncher.launch(arrayOf("*/*"))
                        },
                        prefs = prefs
                    ).also { it.attach() }
                }
                if (zArchiverController == null) {
                    zArchiverController = ZArchiverController(
                        activity = this,
                        prefs = prefs,
                        hostContainer = zArchiverHostContainer,
                        isDarkThemeProvider = { isDarkModeActive() },
                        canonicalModelsDirProvider = { runCatching { exportModelManager.getModelsDir() }.getOrNull() },
                        onPickTreeUri = {
                            runCatching { pickZArchiveTreeLauncher.launch(null) }
                        },
                        onPickSingleFileUri = {
                            runCatching { pickZArchiveDocumentLauncher.launch(arrayOf("*/*")) }
                        },
                        onPickCreateArchiveUri = { mimeType, suggestedName ->
                            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE)
                                type = mimeType
                                putExtra(Intent.EXTRA_TITLE, suggestedName)
                            }
                            runCatching { createZArchiveOutputLauncher.launch(intent) }
                        },
                        onInstallPackageUri = { uri, displayName ->
                            ensureTabInitialized(2)
                            selectStorageSubTab(1)
                            systemToolsController?.openInstallFromUri(uri, displayName)
                        },
                        localAdbEngineProvider = { systemToolsController?.getLocalAdbEngine() },
                        transportClientProvider = { systemToolsController?.getTransportClient() },
                        onOpenAdbTab = {
                            ensureTabInitialized(2)
                            selectStorageSubTab(1)
                        },
                        onOpenCacheCleaner = {
                            ensureTabInitialized(2)
                            selectStorageSubTab(1)
                            systemToolsController?.openCacheCleanerSheet()
                        },
                        onExitToPrimaryTab = { selectSlide(0) }
                    ).also {
                        it.setScreenshotProtection(appLockManager?.shouldUseFlagSecure() == true)
                        it.attach()
                    }
                }
                tabInitialized[2] = true
                // Apply current live theme, FLAG_SECURE, and Duress state after deferred init.
                val liveSecure = appLockManager?.shouldUseFlagSecure() == true
                zArchiverController?.setScreenshotProtection(liveSecure)
                systemToolsController?.refresh()
                zArchiverController?.refresh()
                if (appLockManager?.duressSessionActive == true) {
                    applyDuressDecoyUiState()
                }
            }
            3 -> {
                if (customizeTabController == null) {
                    customizeTabController = CustomizeTabController(
                        activity = this,
                        prefs = prefs,
                        slimeEvolutionManager = slimeEvolutionManager,
                        onFullResync = { performFullSettingsResync() },
                        onReloadSavedSettings = { performFullSettingsResync() }
                    ).also { it.attach() }
                }
                tabInitialized[3] = true
                customizeTabController?.refresh()
                if (appLockManager?.duressSessionActive == true) {
                    applyDuressDecoyUiState()
                }
            }
            4 -> {
                if (moreTabController == null) {
                    moreTabController = MoreTabController(
                        activity = this,
                        prefs = prefs,
                        isAccessibilityEnabled = { isAccessibilityServiceEnabled() },
                        onFixOverlay = { requestOverlayPermissionIfNeeded() },
                        onFixAccessibility = { requestAccessibilityPermission() },
                        onFixWriteSettings = { requestWriteSettingsPermissionIfNeeded() },
                        onFixNotifications = { requestNotificationPermissionSmart() },
                        onFixBatteryOpt = { requestDirectBatteryOptimization() },
                        onFixOemAutostart = { requestBackgroundAutostartPermission() },
                        onOpenClipboardSheet = {
                            guardModuleAccess(AppLockManager.MOD_CLIPBOARD_VAULT) {
                                openSectionBottomSheet(
                                    title = "Focus-Safe Clipboard Vault",
                                    subtitle = "Save and pin snippets inside the Tool Hub Clips tab",
                                    contentView = sheetContentClipboard
                                )
                            }
                        },
                        onOpenAssistiveSheet = {
                            openSectionBottomSheet(
                                title = "Assistive Touch Quick Menu",
                                subtitle = "Torch, lock screen, screenshot and navigation shortcuts",
                                contentView = sheetContentAssistive
                            )
                        },
                        onOpenSmartShotTab = {
                            selectSlide(3)
                            selectCustomizeSubTab(1)
                        },
                        onRagChanged = {
                            homeDashboardController?.refreshRagCountAsync()
                        },
                        onReloadSavedSettings = { performFullSettingsResync() },
                        onOpenGuidedSetup = { guidedSetupController?.showSetupSheet(isFirstRun = false) },
                        onRestartFloatingService = { restartFloatingService(openTestPanel = false) },
                        onOpenExportHub = {
                            ensureTabInitialized(4)
                            dataExportHubController?.openExportHubSheet()
                        }
                    ).also { it.attach() }
                }
                if (androidToolboxController == null) {
                    androidToolboxController = AndroidToolboxController(
                        activity = this,
                        prefs = prefs
                    ).also { it.attach() }
                }
                if (dataExportHubController == null) {
                    val exportModelManager = deferredExportModelManager ?: LocalModelManager(this, prefs).also {
                        deferredExportModelManager = it
                    }
                    val exportOrchestrator = AsmModelOrchestrator.getInstance(this)
                    dataExportHubController = DataExportHubController(
                        activity = this,
                        prefs = prefs,
                        modelManager = exportModelManager,
                        orchestrator = exportOrchestrator,
                        isAccessibilityEnabled = { isAccessibilityServiceEnabled() },
                        buildSettingsBackupJson = {
                            SettingsBackupManager.buildBackupJson(
                                context = this,
                                prefs = prefs,
                                maxPortraitBounds = getMaxBoundsForOrientation(false),
                                maxLandscapeBounds = getMaxBoundsForOrientation(true),
                                perAppRules = getSavedPerAppRulesArray(),
                                btDeviceRules = getSavedBtDeviceRulesArray(),
                                presets = getSavedPresetsArray(),
                                assistiveActions = getAssistiveActionsList(),
                                activePresetKey = KEY_ACTIVE_PRESET_ID
                            )
                        },
                        launchSafCreateDocument = { mimeType, suggestedName ->
                            val safIntent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE)
                                type = mimeType
                                putExtra(Intent.EXTRA_TITLE, suggestedName)
                            }
                            dataExportSafLauncher.launch(safIntent)
                        }
                    ).also { it.attach() }
                }
                tabInitialized[4] = true
                moreTabController?.refresh()
                androidToolboxController?.refresh()
                dataExportHubController?.refresh()
                if (appLockManager?.duressSessionActive == true) {
                    applyDuressDecoyUiState()
                }
            }
        }
    }

    private fun notifyServiceRefreshAppearance() {
        if (!FloatingVolumeService.isInstanceRunning) return
        val intent = Intent(this, FloatingVolumeService::class.java).apply {
            action = FloatingVolumeService.ACTION_REFRESH_APPEARANCE
        }
        runCatching { startService(intent) }
    }

    private fun performFullSettingsResync() {
        loadSavedSettingsIntoViews()
        applyThemeAwareButtonSkins()
        refreshAllSegmentedPills()
        refreshSlimeEvolutionUi()
        refreshDrillDownScents()
        homeDashboardController?.refresh()
        customizeTabController?.refresh()
        moreTabController?.refresh()
        androidToolboxController?.refresh()
        dataExportHubController?.refresh()
        systemToolsController?.refresh()
        zArchiverController?.refresh()
        notifyServiceRefreshAppearance()
        FloatingVolumeWidgetProvider.requestRefresh(this)
        FloatingSleepTimerWidgetProvider.requestRefresh(this)
        PresetPickerWidgetProvider.requestRefresh(this)
        refreshBackupRollbackUi()
        refreshV72GestureAndWidgetViews()
        refreshDynamicLauncherShortcuts()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShortcutIntent(intent)
    }

    private fun setupRootWindowInsets() {
        val initRootL = mainRootLayout.paddingLeft
        val initRootR = mainRootLayout.paddingRight
        val initHeaderL = layoutActivityHeader.paddingLeft
        val initHeaderT = layoutActivityHeader.paddingTop
        val initHeaderR = layoutActivityHeader.paddingRight
        val initHeaderB = layoutActivityHeader.paddingBottom
        val initNavL = bottomNavBar.paddingLeft
        val initNavT = bottomNavBar.paddingTop
        val initNavR = bottomNavBar.paddingRight
        val initNavB = bottomNavBar.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(mainRootLayout) { _, insets ->
            val topBars = insets.getInsets(
                WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val navBars = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            val imeInsets = insets.getInsets(WindowInsetsCompat.Type.ime())
            val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
            val bottomInset = maxOf(imeInsets.bottom, navBars.bottom)
            val sideBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            safeInsetLeft = sideBars.left
            safeInsetTop = topBars.top
            safeInsetRight = sideBars.right
            safeInsetBottom = bottomInset

            // Android 15+ Edge-to-Edge IME guard (Upgrade #4):
            // Hide Bottom Navigation Bar while soft keyboard is visible so it never floats over the IME.
            bottomNavBar.visibility = if (imeVisible) View.GONE else View.VISIBLE
            mainRootLayout.setPadding(
                initRootL + sideBars.left,
                0,
                initRootR + sideBars.right,
                if (imeVisible) bottomInset else 0
            )
            val isLand = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            val headerTopBase = if (isLand) dpI(4) else initHeaderT
            val headerBotBase = if (isLand) dpI(4) else initHeaderB
            layoutActivityHeader.setPadding(
                initHeaderL,
                headerTopBase + topBars.top,
                initHeaderR,
                headerBotBase
            )
            bottomNavBar.setPadding(
                initNavL,
                initNavT,
                initNavR,
                initNavB + navBars.bottom
            )
            asmPanelController?.setImeVisible(imeVisible)
            if (!updatingPositionSliders) {
                syncPositionSlidersForSelectedTarget()
            }
            insets
        }
        ViewCompat.requestApplyInsets(mainRootLayout)
    }

    private fun updateLandscapeChromeCompactness() {
        val isLand = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val navBotPad = dpI(if (isLand) 4 else 8)
        listOf(tabHome, tabChat, tabModels, tabCustomize, tabMore).forEach { tab ->
            tab.setPadding(0, 0, 0, navBotPad)
        }
        ViewCompat.requestApplyInsets(mainRootLayout)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_SLIDE_INDEX, currentSlideIndex)
        outState.putInt(STATE_STORAGE_SUB_TAB, storageSubTabIndex)
        outState.putInt(STATE_CUSTOMIZE_SUB_TAB, customizeSubTabIndex)
        outState.putInt(STATE_MORE_SUB_TAB, moreSubTabIndex)
        outState.putBoolean(STATE_EDITOR_EXPANDED, presetEditorExpanded)
        outState.putString(STATE_EDIT_PRESET_ID, selectedEditPresetId)
    }

    private fun notifyServiceHostAppForeground(inForeground: Boolean) {
        FloatingVolumeService.isHostAppInForeground = inForeground
        if (!FloatingVolumeService.isInstanceRunning) return
        val intent = Intent(this, FloatingVolumeService::class.java).apply {
            action = FloatingVolumeService.ACTION_HOST_APP_FOREGROUND
            putExtra(FloatingVolumeService.EXTRA_IN_APP_FOREGROUND, inForeground)
        }
        try {
            startService(intent)
        } catch (_: Exception) {}
    }

    override fun onResume() {
        super.onResume()
        notifyServiceHostAppForeground(true)
        if (prefs.getLong(FloatingVolumeService.KEY_TEMP_PAUSE_UNTIL_MS, 0L) > 0L) {
            prefs.edit().putLong(FloatingVolumeService.KEY_TEMP_PAUSE_UNTIL_MS, 0L).apply()
        }
        prefs.registerOnSharedPreferenceChangeListener(this)
        audioManager.registerAudioDeviceCallback(audioRouteCallback, uiHandler)
        updatePermissionUi()
        updateServiceButtonsUi()
        updateAudioRouteBadge()
        updatePresetPriorityStatusRow()
        updateCurrentOrientationLabel()
        refreshSavedPositionsText()
        syncPositionSlidersForSelectedTarget()
        refreshAllSegmentedPills()
        refreshSlimeEvolutionUi()
        refreshDrillDownScents()
        homeDashboardController?.refresh()
        homeDashboardController?.setHomeSlimeVisible(currentSlideIndex == 0)
        customizeTabController?.refresh()
        customizeTabController?.setOrbsPreviewVisible(currentSlideIndex == 3 && customizeSubTabIndex == 1)
        moreTabController?.refresh()
        androidToolboxController?.refresh()
        dataExportHubController?.refresh()
        appStorageManagerController?.refresh()
        systemToolsController?.refresh()
        zArchiverController?.refresh()
        guidedSetupController?.refreshIfShowing()
        refreshHeaderTelemetry()
        refreshGameHubHeaderUi()
        val returningFromGameHub = GameHubActivity.consumeValidReturnToken(SystemClock.elapsedRealtime())
        val returningFromSketch = SketchMiniActivity.consumeValidReturnToken(SystemClock.elapsedRealtime())
        val consumeSketchAttachBypass = skipNextAutoRelockOnce
        skipNextAutoRelockOnce = false
        val mgr = appLockManager
        val btTrustedBypass = mgr?.getConfig()?.trustedBtRelaxationEnabled == true && isBluetoothAudioConnectedLocal()
        if (!returningFromGameHub && !returningFromSketch && !consumeSketchAttachBypass && !btTrustedBypass) {
            mgr?.checkAutoRelockOnResume()
        }
        applyFlagSecurePolicy()
        refreshAppLockBadge()
        refreshDynamicLauncherShortcuts()
        if (appLockManager?.isAppLocked == true) {
            showSelfLockGate(forSettings = false)
        } else {
            applyDuressDecoyUiState()
        }
    }

    override fun onPause() {
        super.onPause()
        biometricCancelSignal?.cancel()
        biometricCancelSignal = null
        appLockManager?.markBackgrounded()
        voiceLabController?.releaseAll()
        homeDashboardController?.setHomeSlimeVisible(false)
        customizeTabController?.setOrbsPreviewVisible(false)
        notifyServiceHostAppForeground(false)
        prefs.unregisterOnSharedPreferenceChangeListener(this)
        audioManager.unregisterAudioDeviceCallback(audioRouteCallback)
    }

    override fun onStop() {
        super.onStop()
        prefs.edit()
            .putInt(KEY_STORAGE_SUB_TAB, storageSubTabIndex)
            .apply()
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        when (key) {
            FloatingVolumeService.KEY_IS_SERVICE_RUNNING -> {
                updateServiceButtonsUi()
            }
            FloatingVolumeService.KEY_MANUAL_OVERRIDE,
            FloatingVolumeService.KEY_ACTIVE_APP_RULE_LABEL,
            FloatingVolumeService.KEY_ACTIVE_BT_RULE_NAME,
            FloatingVolumeService.KEY_IS_PROTECTED_APP_HIDDEN,
            KEY_ACTIVE_PRESET_ID -> {
                updatePresetPriorityStatusRow()
                refreshGameHubHeaderUi()
            }
            FloatingVolumeService.KEY_EXTRA_DIM_ENABLED -> {
                if (!syncingViews) {
                    syncingViews = true
                    switchExtraDim.isChecked = prefs.getBoolean(FloatingVolumeService.KEY_EXTRA_DIM_ENABLED, false)
                    syncingViews = false
                }
            }
            FloatingVolumeService.KEY_BT_DEVICE_RULES_JSON -> {
                renderBtDeviceRules()
                updatePresetPriorityStatusRow()
            }
            FloatingVolumeService.KEY_BT_DEVICE_RULES_ENABLED -> {
                if (!syncingViews) {
                    syncingViews = true
                    switchBtDeviceRules.isChecked = prefs.getBoolean(
                        FloatingVolumeService.KEY_BT_DEVICE_RULES_ENABLED,
                        true
                    )
                    syncingViews = false
                }
                updatePresetPriorityStatusRow()
            }
            FloatingVolumeService.KEY_EQ_ENABLED,
            FloatingVolumeService.KEY_EQ_PRESET_ID,
            FloatingVolumeService.KEY_EQ_BANDS_CSV,
            FloatingVolumeService.KEY_EQ_BASS_BOOST_PCT -> {
                if (!syncingViews) {
                    syncingViews = true
                    switchEqEnabled.isChecked = prefs.getBoolean(
                        FloatingVolumeService.KEY_EQ_ENABLED,
                        true
                    )
                    val bass = prefs.getInt(FloatingVolumeService.KEY_EQ_BASS_BOOST_PCT, 20).coerceIn(0, 100)
                    seekBarEqBassBoost.progress = bass
                    tvEqBassValue.text = "$bass%"
                    syncingViews = false
                }
                updateEqSummaryUi()
            }
            FloatingVolumeService.KEY_PRESET_APPLY_SEQ,
            FloatingVolumeService.KEY_AUDIO_DEVICE_MODE -> {
                if (!syncingViews && !suppressPrefReload) {
                    loadSavedSettingsIntoViews()
                } else {
                    updatePresetPriorityStatusRow()
                }
            }
            FloatingVolumeService.KEY_POS_X_PORTRAIT,
            FloatingVolumeService.KEY_POS_Y_PORTRAIT,
            FloatingVolumeService.KEY_POS_X_LANDSCAPE,
            FloatingVolumeService.KEY_POS_Y_LANDSCAPE -> {
                if (!updatingPositionSliders) {
                    refreshSavedPositionsText()
                    syncPositionSlidersForSelectedTarget()
                }
            }
            FloatingVolumeService.KEY_POSITION_LOCKED -> {
                if (!syncingViews) {
                    syncingViews = true
                    switchLockPosition.isChecked = prefs.getBoolean(FloatingVolumeService.KEY_POSITION_LOCKED, false)
                    syncingViews = false
                }
            }
            FloatingVolumeService.KEY_EDGE_SNAP_ENABLED -> {
                if (!syncingViews) {
                    syncingViews = true
                    switchEdgeSnap.isChecked = prefs.getBoolean(FloatingVolumeService.KEY_EDGE_SNAP_ENABLED, true)
                    syncingViews = false
                }
            }
            FloatingVolumeService.KEY_ACCIDENTAL_VOLUME_GUARD -> {
                if (!syncingViews) {
                    syncingViews = true
                    switchAccidentalVolumeGuard.isChecked = prefs.getBoolean(FloatingVolumeService.KEY_ACCIDENTAL_VOLUME_GUARD, false)
                    syncingViews = false
                }
            }
            LocalAiAgentController.KEY_AI_ORB_ENABLED,
            SmartScreenshotController.KEY_SMART_SHOT_ENABLED -> {
                if (!syncingViews) {
                    syncingViews = true
                    switchSmartShotEnabled.isChecked = prefs.getBoolean(
                        LocalAiAgentController.KEY_AI_ORB_ENABLED,
                        LocalAiAgentController.DEFAULT_ORB_ENABLED
                    )
                    syncingViews = false
                }
                homeDashboardController?.refresh()
                customizeTabController?.refresh()
            }
            SlimeEvolutionManager.KEY_ACTIVE_FORM,
            SlimeEvolutionManager.KEY_UNLOCK_ALL,
            SlimeEvolutionManager.KEY_XP_POINTS -> {
                refreshSlimeEvolutionUi()
                homeDashboardController?.refresh()
                customizeTabController?.refresh()
            }
            LocalModelManager.KEY_ACTIVE_MODEL_PATH,
            LocalModelManager.KEY_ACTIVE_MODEL_NAME -> {
                refreshAiModelManagerUi()
            }
            SmartScreenshotController.KEY_KEEP_PROJECTION_ALIVE,
            SmartScreenshotController.KEY_PROJECTION_TIMEOUT_MIN,
            SmartScreenshotController.KEY_PROJECTION_ACTIVE_UNTIL_MS -> {
                if (!syncingViews) {
                    syncingViews = true
                    switchShotKeepProjectionAlive.isChecked = prefs.getBoolean(
                        SmartScreenshotController.KEY_KEEP_PROJECTION_ALIVE,
                        SmartScreenshotController.DEFAULT_KEEP_PROJECTION_ALIVE
                    )
                    syncingViews = false
                }
                updateShotTimeoutButtonsUi()
                refreshSmartShotSessionStatusUi()
            }
            FloatingVolumeService.KEY_BRIGHTNESS_HANDLE_ENABLED -> {
                if (!syncingViews) {
                    syncingViews = true
                    switchBrightnessHandle.isChecked = prefs.getBoolean(
                        FloatingVolumeService.KEY_BRIGHTNESS_HANDLE_ENABLED,
                        false
                    )
                    syncingViews = false
                }
                if (!updatingPositionSliders) {
                    syncPositionSlidersForSelectedTarget()
                }
            }
            FloatingVolumeService.KEY_AVOID_SAFE_ZONES,
            FloatingVolumeService.KEY_BRIGHTNESS_COLOR,
            FloatingVolumeService.KEY_BRIGHTNESS_POS_X_PORTRAIT,
            FloatingVolumeService.KEY_BRIGHTNESS_POS_Y_PORTRAIT,
            FloatingVolumeService.KEY_BRIGHTNESS_POS_X_LANDSCAPE,
            FloatingVolumeService.KEY_BRIGHTNESS_POS_Y_LANDSCAPE -> {
                if (!updatingPositionSliders) {
                    syncPositionSlidersForSelectedTarget()
                }
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val isLand = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE
        updateLandscapeChromeCompactness()
        updateCurrentOrientationLabel()
        orientTargetLandscape = isLand
        updateOrientTargetButtonsUi()
        syncPositionSlidersForSelectedTarget()
        refreshSavedPositionsText()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                swipeStartX = ev.rawX
                swipeStartY = ev.rawY
                swipeLockedAxis = 0
                swipeEligible = isPointInsideView(slideViewport, ev.rawX.toInt(), ev.rawY.toInt()) &&
                    !isTouchInsideInteractiveHorizontalView(ev.rawX.toInt(), ev.rawY.toInt(), scrollDir = 0)
            }

            MotionEvent.ACTION_MOVE -> {
                if (swipeEligible) {
                    val dx = ev.rawX - swipeStartX
                    val dy = ev.rawY - swipeStartY
                    if (swipeLockedAxis == 0 && (abs(dx) > touchSlopPx || abs(dy) > touchSlopPx)) {
                        val wantsHorizontal = abs(dx) > abs(dy) * 1.15f
                        if (wantsHorizontal) {
                            val scrollDir = if (dx > 0f) -1 else 1
                            if (isTouchInsideInteractiveHorizontalView(swipeStartX.toInt(), swipeStartY.toInt(), scrollDir)) {
                                swipeEligible = false
                                swipeLockedAxis = 2
                                return super.dispatchTouchEvent(ev)
                            }
                            swipeLockedAxis = 1
                            val cancelEvent = MotionEvent.obtain(ev).apply {
                                action = MotionEvent.ACTION_CANCEL
                            }
                            super.dispatchTouchEvent(cancelEvent)
                            cancelEvent.recycle()
                        } else {
                            swipeLockedAxis = 2
                        }
                    }
                    if (swipeLockedAxis == 1) {
                        val activeView = slideViewForIndex(currentSlideIndex)
                        val clampedDrag = dx.coerceIn(-dpF(90f), dpF(90f))
                        activeView.translationX = clampedDrag * 0.35f
                        return true
                    }
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (swipeEligible && swipeLockedAxis == 1) {
                    val dx = ev.rawX - swipeStartX
                    val activeView = slideViewForIndex(currentSlideIndex)
                    activeView.animate().translationX(0f).setDuration(140L).start()

                    val minSwipePx = dpF(42f).coerceAtLeast(touchSlopPx * 1.8f)
                    if (ev.actionMasked == MotionEvent.ACTION_UP && abs(dx) >= minSwipePx) {
                        if (dx < 0 && currentSlideIndex < 4) {
                            selectSlide(currentSlideIndex + 1, direction = 1)
                        } else if (dx > 0 && currentSlideIndex > 0) {
                            selectSlide(currentSlideIndex - 1, direction = -1)
                        }
                    }
                    swipeEligible = false
                    swipeLockedAxis = 0
                    return true
                }
                swipeEligible = false
                swipeLockedAxis = 0
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun isPointInsideView(v: View, rawX: Int, rawY: Int): Boolean {
        val rect = Rect()
        v.getGlobalVisibleRect(rect)
        return rect.contains(rawX, rawY)
    }

    private fun isTouchInsideInteractiveHorizontalView(rawX: Int, rawY: Int, scrollDir: Int): Boolean {
        fun checkView(v: View?): Boolean {
            if (v == null || v.visibility != View.VISIBLE) return false
            val rect = Rect()
            if (!v.getGlobalVisibleRect(rect) || !rect.contains(rawX, rawY)) return false
            if (v is EditText || v is SeekBar || v is Spinner || v is android.widget.CompoundButton) {
                return true
            }
            if (v is HorizontalScrollView) {
                return true
            }
            if (scrollDir != 0 && v.canScrollHorizontally(scrollDir)) {
                return true
            }
            if (v is ViewGroup) {
                for (i in v.childCount - 1 downTo 0) {
                    if (checkView(v.getChildAt(i))) return true
                }
            }
            return false
        }
        if (currentSlideIndex == 2 && ::layoutStorageSubTabs.isInitialized && isPointInsideView(layoutStorageSubTabs, rawX, rawY)) {
            return true
        }
        if (currentSlideIndex == 2 && storageSubTabIndex == 1 && systemToolsController?.isPointInsideInteractiveHorizontal(rawX.toFloat(), rawY.toFloat()) == true) {
            return true
        }
        if (currentSlideIndex == 2 && storageSubTabIndex == 2 && zArchiverController?.isPointInsideInteractiveHorizontal(rawX, rawY) == true) {
            return true
        }
        return checkView(slideViewForIndex(currentSlideIndex))
    }

    private fun slideViewForIndex(idx: Int): View {
        return when (idx) {
            1 -> slideChat
            2 -> slideModels
            3 -> slideCustomize
            4 -> slideMore
            else -> slideHome
        }
    }

    private fun dpF(dp: Float): Float = dp * resources.displayMetrics.density
    private fun dpI(dp: Int): Int = (dp * resources.displayMetrics.density).toInt().coerceAtLeast(1)

    private fun isDarkModeActive(): Boolean = true

    private fun makePillDrawable(
        fillHex: String,
        strokeHex: String? = null,
        strokeWidthDp: Int = 1,
        radiusDp: Float = 10f
    ): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(radiusDp)
            setColor(Color.parseColor(fillHex))
            if (strokeHex != null) {
                setStroke(dpI(strokeWidthDp), Color.parseColor(strokeHex))
            }
        }
    }

    private fun bindViews() {
        mainRootLayout = findViewById(R.id.mainRootLayout)
        layoutActivityHeader = findViewById(R.id.layoutActivityHeader)
        layoutHeaderInfo = findViewById(R.id.layoutHeaderInfo)
        tvHeaderStatus = findViewById(R.id.tvHeaderStatus)
        layoutGameModePillHit = findViewById(R.id.layoutGameModePillHit)
        tvGameModePill = findViewById(R.id.tvGameModePill)
        layoutHeaderEnginePill = findViewById(R.id.layoutHeaderEnginePill)
        tvHeaderEnginePill = findViewById(R.id.tvHeaderEnginePill)
        layoutHeaderServiceHit = findViewById(R.id.layoutHeaderServiceHit)
        tvHeaderServicePill = findViewById(R.id.tvHeaderServicePill)
        layoutHeaderSearchHit = findViewById(R.id.layoutHeaderSearchHit)
        btnHeaderSearch = findViewById(R.id.btnHeaderSearch)
        layoutHeaderVoiceLabHit = findViewById(R.id.layoutHeaderVoiceLabHit)
        btnHeaderVoiceLab = findViewById(R.id.btnHeaderVoiceLab)
        layoutSketchHit = findViewById(R.id.layoutSketchHit)
        btnSketch = findViewById(R.id.btnSketch)
        layoutGameHubHit = findViewById(R.id.layoutGameHubHit)
        btnGameHub = findViewById(R.id.btnGameHub)
        layoutAppLockHit = findViewById(R.id.layoutAppLockHit)
        btnAppLock = findViewById(R.id.btnAppLock)
        appLockOverlayContainer = findViewById(R.id.appLockOverlayContainer)
        headerHairlineDivider = findViewById(R.id.headerHairlineDivider)

        slideViewport = findViewById(R.id.slideViewport)
        slideHome = findViewById(R.id.slideHome)
        slideChat = findViewById(R.id.slideChat)
        slideModels = findViewById(R.id.slideModels)
        layoutStorageSubTabs = findViewById(R.id.layoutStorageSubTabs)
        btnStorageModels = findViewById(R.id.btnStorageModels)
        btnStorageSystemTools = findViewById(R.id.btnStorageSystemTools)
        btnStorageZArchiver = findViewById(R.id.btnStorageZArchiver)
        scrollStorageModels = findViewById(R.id.scrollStorageModels)
        scrollStorageSystemTools = findViewById(R.id.scrollStorageSystemTools)
        scrollStorageZArchiver = findViewById(R.id.scrollStorageZArchiver)
        modelsHostContainer = findViewById(R.id.modelsHostContainer)
        systemToolsHostContainer = findViewById(R.id.systemToolsHostContainer)
        zArchiverHostContainer = findViewById(R.id.zArchiverHostContainer)
        slideCustomize = findViewById(R.id.slideCustomize)
        btnCustomizeHandle = findViewById(R.id.btnCustomizeHandle)
        btnCustomizeOrbs = findViewById(R.id.btnCustomizeOrbs)
        btnCustomizePanel = findViewById(R.id.btnCustomizePanel)
        customizeSubHandle = findViewById(R.id.customizeSubHandle)
        customizeSubOrbs = findViewById(R.id.customizeSubOrbs)
        customizeSubPanel = findViewById(R.id.customizeSubPanel)
        slideMore = findViewById(R.id.slideMore)
        tabStorageHubContainer = findViewById(R.id.tabStorageHubContainer)
        btnMoreSettings = findViewById(R.id.btnMoreSettings)
        btnMorePermissions = findViewById(R.id.btnMorePermissions)
        slideSettings = findViewById(R.id.slideSettings)
        slidePermissions = findViewById(R.id.slidePermissions)

        bottomNavBar = findViewById(R.id.bottomNavBar)
        tabHome = findViewById(R.id.tabHome)
        tabChat = findViewById(R.id.tabChat)
        tabModels = findViewById(R.id.tabModels)
        tabCustomize = findViewById(R.id.tabCustomize)
        tabMore = findViewById(R.id.tabMore)
        tabIndicatorHome = findViewById(R.id.tabIndicatorHome)
        tabIndicatorChat = findViewById(R.id.tabIndicatorChat)
        tabIndicatorModels = findViewById(R.id.tabIndicatorModels)
        tabIndicatorCustomize = findViewById(R.id.tabIndicatorCustomize)
        tabIndicatorMore = findViewById(R.id.tabIndicatorMore)
        ivTabHome = findViewById(R.id.ivTabHome)
        ivTabChat = findViewById(R.id.ivTabChat)
        ivTabModels = findViewById(R.id.ivTabModels)
        ivTabCustomize = findViewById(R.id.ivTabCustomize)
        ivTabMore = findViewById(R.id.ivTabMore)
        tvTabHome = findViewById(R.id.tvTabHome)
        tvTabChat = findViewById(R.id.tvTabChat)
        tvTabModels = findViewById(R.id.tvTabModels)
        tvTabCustomize = findViewById(R.id.tvTabCustomize)
        tvTabMore = findViewById(R.id.tvTabMore)
        viewPermDot = findViewById(R.id.viewPermDot)

        val sharedModelManager = LocalModelManager(this, prefs)
        val sharedOrchestrator = AsmModelOrchestrator.getInstance(this)
        storageHubController = StorageHubController(
            context = this,
            container = tabStorageHubContainer,
            isDark = isDarkModeActive(),
            isFullFlavor = BuildConfig.IS_FULL_EDITION,
            orchestrator = sharedOrchestrator,
            modelManager = sharedModelManager,
            embedInParentScroll = true,
            isDarkProvider = { isDarkModeActive() },
            onOverviewModeChanged = { showLegacy ->
                modelsHostContainer.visibility = if (showLegacy) View.VISIBLE else View.GONE
            },
            onPickVoiceModelSaf = { preset ->
                pendingVoiceModelSafPreset = preset
                pickVoiceModelSafLauncher.launch(arrayOf("*/*"))
            }
        )
        appStorageManagerController = AppStorageManagerController(
            context = this,
            prefs = prefs,
            modelManager = sharedModelManager,
            orchestrator = sharedOrchestrator,
            onModelsInventoryChanged = {
                asmPanelController?.onExternalModelsInventoryChanged()
                refreshHeaderTelemetry()
            },
            onExportModelBinary = { sourceFile, pairedMmproj, displayName, roleLabel ->
                dataExportHubController?.startModelBinarySafExport(
                    sourceFile = sourceFile,
                    pairedMmproj = pairedMmproj,
                    displayName = displayName,
                    roleLabel = roleLabel
                )
            }
        )

        asmPanelController = AsmChatPanelController(
            context = this,
            chatHost = slideChat,
            modelsHost = modelsHostContainer,
            onPickByomGguf = { pickByomGgufLauncher.launch(arrayOf("*/*")) },
            onPickRagTxt = { pickRagTxtLauncher.launch(arrayOf("text/plain", "text/*", "*/*")) },
            onPickGalleryImage = { pickGalleryOcrLauncher.launch(arrayOf("image/*")) },
            onCaptureCameraImage = {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                    captureCameraOcrLauncher.launch(null)
                } else {
                    pendingCameraOcrLaunch = true
                    cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                }
            },
            sharedModelManager = sharedModelManager,
            storageManagerController = appStorageManagerController,
            onExportSingleChat = { session, format ->
                dataExportHubController?.startSingleChatSafExport(session, format)
            }
        ).also { it.attach() }

        tvHomeServiceHint = findViewById(R.id.tvHomeServiceHint)
        cardHomeAccessibilityTip = findViewById(R.id.cardHomeAccessibilityTip)
        tvHomeAccessibilityTipTitle = findViewById(R.id.tvHomeAccessibilityTipTitle)
        tvHomeAccessibilityTipBody = findViewById(R.id.tvHomeAccessibilityTipBody)
        btnHomeEnableAccessibility = findViewById(R.id.btnHomeEnableAccessibility)
        tvPermissionStatus = findViewById(R.id.tvPermissionStatus)
        tvAutostartStatus = findViewById(R.id.tvAutostartStatus)
        tvWriteSettingsStatus = findViewById(R.id.tvWriteSettingsStatus)
        tvUsageAccessStatus = findViewById(R.id.tvUsageAccessStatus)
        tvAccessibilityStatus = findViewById(R.id.tvAccessibilityStatus)
        tvAccessibilityHealthDetail = findViewById(R.id.tvAccessibilityHealthDetail)
        btnOverlayPermission = findViewById(R.id.btnOverlayPermission)
        btnAutostartPermission = findViewById(R.id.btnAutostartPermission)
        btnWriteSettingsPermission = findViewById(R.id.btnWriteSettingsPermission)
        btnUsageAccessPermission = findViewById(R.id.btnUsageAccessPermission)
        btnAccessibilityPermission = findViewById(R.id.btnAccessibilityPermission)
        btnOpenAppInfoRestricted = findViewById(R.id.btnOpenAppInfoRestricted)
        btnAccessibilityBatteryFix = findViewById(R.id.btnAccessibilityBatteryFix)
        tvMicPermissionStatus = findViewById(R.id.tvMicPermissionStatus)
        btnMicPermission = findViewById(R.id.btnMicPermission)
        tvCameraPermissionStatus = findViewById(R.id.tvCameraPermissionStatus)
        btnCameraPermission = findViewById(R.id.btnCameraPermission)
        tvBtPermissionStatus = findViewById(R.id.tvBtPermissionStatus)
        btnBtPermission = findViewById(R.id.btnBtPermission)
        btnToggleOemTips = findViewById(R.id.btnToggleOemTips)
        layoutOemTipsBody = findViewById(R.id.layoutOemTipsBody)
        btnStartService = findViewById(R.id.btnStartService)
        btnStopService = findViewById(R.id.btnStopService)

        btnEditPresets = findViewById(R.id.btnEditPresets)
        layoutPresetStatusRow = findViewById(R.id.layoutPresetStatusRow)
        tvActiveRuleStatus = findViewById(R.id.tvActiveRuleStatus)
        tvPresetSyncBadge = findViewById(R.id.tvPresetSyncBadge)
        layoutPresetManage = findViewById(R.id.layoutPresetManage)
        tvEditingPresetLabel = findViewById(R.id.tvEditingPresetLabel)
        btnSaveCurrentToPreset = findViewById(R.id.btnSaveCurrentToPreset)
        btnDeletePresetInline = findViewById(R.id.btnDeletePresetInline)
        etEditPresetName = findViewById(R.id.etEditPresetName)
        spinnerEditPresetSingleTap = findViewById(R.id.spinnerEditPresetSingleTap)
        spinnerEditPresetIcon = findViewById(R.id.spinnerEditPresetIcon)
        etEditPresetOpacity = findViewById(R.id.etEditPresetOpacity)
        etEditPresetMaxCap = findViewById(R.id.etEditPresetMaxCap)
        btnEditPresetColor = findViewById(R.id.btnEditPresetColor)
        etNewPresetName = findViewById(R.id.etNewPresetName)
        btnAddPresetInline = findViewById(R.id.btnAddPresetInline)
        presetContainer = findViewById(R.id.presetContainer)
        btnResetPresets = findViewById(R.id.btnResetPresets)
        btnExportBackup = findViewById(R.id.btnExportBackup)
        btnImportBackup = findViewById(R.id.btnImportBackup)
        tvBackupRollbackStatus = findViewById(R.id.tvBackupRollbackStatus)
        btnUndoBackupRestore = findViewById(R.id.btnUndoBackupRestore)

        tvCurrentAudioRoute = findViewById(R.id.tvCurrentAudioRoute)
        btnDeviceOff = findViewById(R.id.btnDeviceOff)
        btnDeviceAuto = findViewById(R.id.btnDeviceAuto)
        btnDeviceToast = findViewById(R.id.btnDeviceToast)
        layoutDevicePresets = findViewById(R.id.layoutDevicePresets)
        spinnerHeadphonePreset = findViewById(R.id.spinnerHeadphonePreset)
        spinnerSpeakerPreset = findViewById(R.id.spinnerSpeakerPreset)
        switchBtDeviceRules = findViewById(R.id.switchBtDeviceRules)
        btnAddBtDeviceRule = findViewById(R.id.btnAddBtDeviceRule)
        btDeviceRulesContainer = findViewById(R.id.btDeviceRulesContainer)

        switchSwipeScrub = findViewById(R.id.switchSwipeScrub)
        switchSingleTapSlider = findViewById(R.id.switchSingleTapSlider)
        switchSmoothFade = findViewById(R.id.switchSmoothFade)
        switchHideFullscreen = findViewById(R.id.switchHideFullscreen)
        switchPauseProtectedApps = findViewById(R.id.switchPauseProtectedApps)
        switchHoldRepeat = findViewById(R.id.switchHoldRepeat)
        switchAutoBoot = findViewById(R.id.switchAutoBoot)
        switchLockPosition = findViewById(R.id.switchLockPosition)
        switchEdgeSnap = findViewById(R.id.switchEdgeSnap)
        switchAccidentalVolumeGuard = findViewById(R.id.switchAccidentalVolumeGuard)
        switchRotateToast = findViewById(R.id.switchRotateToast)
        switchOledPixelShift = findViewById(R.id.switchOledPixelShift)
        switchAvoidSafeZones = findViewById(R.id.switchAvoidSafeZones)
        switchBrightnessHandle = findViewById(R.id.switchBrightnessHandle)
        switchBrightnessInSlider = findViewById(R.id.switchBrightnessInSlider)
        switchQuietHours = findViewById(R.id.switchQuietHours)
        switchDndSync = findViewById(R.id.switchDndSync)
        switchPerAppRules = findViewById(R.id.switchPerAppRules)

        btnBrightLeft = findViewById(R.id.btnBrightLeft)
        btnBrightRight = findViewById(R.id.btnBrightRight)
        seekBarBrightnessWidth = findViewById(R.id.seekBarBrightnessWidth)
        tvBrightnessWidthValue = findViewById(R.id.tvBrightnessWidthValue)
        seekBarBrightnessHeight = findViewById(R.id.seekBarBrightnessHeight)
        tvBrightnessHeightValue = findViewById(R.id.tvBrightnessHeightValue)

        spinnerGestureDoubleTap = findViewById(R.id.spinnerGestureDoubleTap)
        spinnerGestureTripleTap = findViewById(R.id.spinnerGestureTripleTap)
        spinnerGestureInwardFlick = findViewById(R.id.spinnerGestureInwardFlick)
        spinnerGestureLockedLongPress = findViewById(R.id.spinnerGestureLockedLongPress)
        spinnerGestureSwipeUpDiagonal = findViewById(R.id.spinnerGestureSwipeUpDiagonal)
        spinnerGestureSwipeDownDiagonal = findViewById(R.id.spinnerGestureSwipeDownDiagonal)

        btnSkinAndroid14 = findViewById(R.id.btnSkinAndroid14)
        btnSkinIos = findViewById(R.id.btnSkinIos)
        btnSkinMiui = findViewById(R.id.btnSkinMiui)
        btnSkinOneUi = findViewById(R.id.btnSkinOneUi)
        btnSkinWave = findViewById(R.id.btnSkinWave)
        btnSkinLiquidGlass = findViewById(R.id.btnSkinLiquidGlass)
        btnSkinNothingDot = findViewById(R.id.btnSkinNothingDot)
        switchShowAllStreamsInPanel = findViewById(R.id.switchShowAllStreamsInPanel)
        switchSmartShotEnabled = findViewById(R.id.switchSmartShotEnabled)
        switchOrbAutoFade = findViewById(R.id.switchOrbAutoFade)
        switchAiAutoReadScreen = findViewById(R.id.switchAiAutoReadScreen)
        switchAiAllowAutomation = findViewById(R.id.switchAiAllowAutomation)
        switchAiAutoSpeak = findViewById(R.id.switchAiAutoSpeak)
        tvSlimeEvolutionSummary = findViewById(R.id.tvSlimeEvolutionSummary)
        progressSlimeEvolution = findViewById(R.id.progressSlimeEvolution)
        btnSlimeFormPlayful = findViewById(R.id.btnSlimeFormPlayful)
        btnSlimeFormUtility = findViewById(R.id.btnSlimeFormUtility)
        btnSlimeFormAnime = findViewById(R.id.btnSlimeFormAnime)
        switchSlimePokeQuips = findViewById(R.id.switchSlimePokeQuips)
        switchSlimeUnlockAll = findViewById(R.id.switchSlimeUnlockAll)
        slimeEvolutionManager = SlimeEvolutionManager(this, prefs)
        btnOrbProviderLens = findViewById(R.id.btnOrbProviderLens)
        btnOrbProviderOffline = findViewById(R.id.btnOrbProviderOffline)
        btnToggleGoogleLensFallback = findViewById(R.id.btnToggleGoogleLensFallback)
        layoutGoogleLensFallbackBody = findViewById(R.id.layoutGoogleLensFallbackBody)
        tvAiGoogleSessionStatus = findViewById(R.id.tvAiGoogleSessionStatus)
        btnAiGoogleSignIn = findViewById(R.id.btnAiGoogleSignIn)
        btnAiGoogleClearSession = findViewById(R.id.btnAiGoogleClearSession)
        tvAiActiveModelStatus = findViewById(R.id.tvAiActiveModelStatus)
        btnOpenModelsFromOrb = findViewById(R.id.btnOpenModelsFromOrb)
        localModelManager = LocalModelManager(this, prefs)
        switchShotMagnifier = findViewById(R.id.switchShotMagnifier)
        tvOrbSizeValue = findViewById(R.id.tvOrbSizeValue)
        seekBarOrbSize = findViewById(R.id.seekBarOrbSize)
        tvOrbOpacityValue = findViewById(R.id.tvOrbOpacityValue)
        seekBarOrbOpacity = findViewById(R.id.seekBarOrbOpacity)
        btnAgentCatOrbs = findViewById(R.id.btnAgentCatOrbs)
        btnAgentCatPersonality = findViewById(R.id.btnAgentCatPersonality)
        layoutOrbSkinsRow = findViewById(R.id.layoutOrbSkinsRow)
        layoutPersonalitySkinsRow = findViewById(R.id.layoutPersonalitySkinsRow)
        btnOrbSkinSlime = findViewById(R.id.btnOrbSkinSlime)
        btnOrbSkinClassic = findViewById(R.id.btnOrbSkinClassic)
        btnOrbSkinCyber = findViewById(R.id.btnOrbSkinCyber)
        btnOrbSkinPlasma = findViewById(R.id.btnOrbSkinPlasma)
        btnOrbColorModeSingle = findViewById(R.id.btnOrbColorModeSingle)
        btnOrbColorModeRgb = findViewById(R.id.btnOrbColorModeRgb)
        viewOrbColorPreview = findViewById(R.id.viewOrbColorPreview)
        tvOrbColorHexValue = findViewById(R.id.tvOrbColorHexValue)
        btnOrbColorSky = findViewById(R.id.btnOrbColorSky)
        btnOrbColorViolet = findViewById(R.id.btnOrbColorViolet)
        btnOrbColorEmerald = findViewById(R.id.btnOrbColorEmerald)
        btnOrbColorRose = findViewById(R.id.btnOrbColorRose)
        btnOrbColorAmber = findViewById(R.id.btnOrbColorAmber)
        switchOrbAnimAwake = findViewById(R.id.switchOrbAnimAwake)
        btnOrbReactCalm = findViewById(R.id.btnOrbReactCalm)
        btnOrbReactBalanced = findViewById(R.id.btnOrbReactBalanced)
        btnOrbReactLively = findViewById(R.id.btnOrbReactLively)
        btnOrbFade2m = findViewById(R.id.btnOrbFade2m)
        btnOrbFade5m = findViewById(R.id.btnOrbFade5m)
        btnOrbFade10m = findViewById(R.id.btnOrbFade10m)
        btnOrbShrink5 = findViewById(R.id.btnOrbShrink5)
        btnOrbShrink10 = findViewById(R.id.btnOrbShrink10)
        btnOrbShrink15 = findViewById(R.id.btnOrbShrink15)
        btnOrbTapDock = findViewById(R.id.btnOrbTapDock)
        btnOrbTapCircle = findViewById(R.id.btnOrbTapCircle)
        btnOrbTapCard = findViewById(R.id.btnOrbTapCard)
        btnShotModeRect = findViewById(R.id.btnShotModeRect)
        btnShotModeOval = findViewById(R.id.btnShotModeOval)
        btnShotModeLasso = findViewById(R.id.btnShotModeLasso)
        btnShotModePolygon = findViewById(R.id.btnShotModePolygon)
        btnShotModeMulti = findViewById(R.id.btnShotModeMulti)
        tvShotBorderWidthValue = findViewById(R.id.tvShotBorderWidthValue)
        seekBarShotBorderWidth = findViewById(R.id.seekBarShotBorderWidth)
        tvShotCornerRadiusValue = findViewById(R.id.tvShotCornerRadiusValue)
        seekBarShotCornerRadius = findViewById(R.id.seekBarShotCornerRadius)
        switchShotSolidBg = findViewById(R.id.switchShotSolidBg)
        switchShotKeepProjectionAlive = findViewById(R.id.switchShotKeepProjectionAlive)
        btnShotTimeout5 = findViewById(R.id.btnShotTimeout5)
        btnShotTimeout10 = findViewById(R.id.btnShotTimeout10)
        btnShotTimeout15 = findViewById(R.id.btnShotTimeout15)
        btnShotTimeout30 = findViewById(R.id.btnShotTimeout30)
        tvShotSessionStatus = findViewById(R.id.tvShotSessionStatus)
        btnStopCaptureSession = findViewById(R.id.btnStopCaptureSession)
        switchExtraDim = findViewById(R.id.switchExtraDim)
        tvExtraDimOpacityValue = findViewById(R.id.tvExtraDimOpacityValue)
        seekBarExtraDimOpacity = findViewById(R.id.seekBarExtraDimOpacity)
        tvExtraDimWarmthValue = findViewById(R.id.tvExtraDimWarmthValue)
        seekBarExtraDimWarmth = findViewById(R.id.seekBarExtraDimWarmth)
        switchEqEnabled = findViewById(R.id.switchEqEnabled)
        tvEqPresetSummary = findViewById(R.id.tvEqPresetSummary)
        tvEqBassValue = findViewById(R.id.tvEqBassValue)
        seekBarEqBassBoost = findViewById(R.id.seekBarEqBassBoost)
        switchClipboardVaultEnabled = findViewById(R.id.switchClipboardVaultEnabled)
        switchEdgeGestures = findViewById(R.id.switchEdgeGestures)
        switchAssistiveMenu = findViewById(R.id.switchAssistiveMenu)
        tvAssistiveSummary = findViewById(R.id.tvAssistiveSummary)
        btnConfigureAssistiveActions = findViewById(R.id.btnConfigureAssistiveActions)
        btnSleep15 = findViewById(R.id.btnSleep15)
        btnSleep30 = findViewById(R.id.btnSleep30)
        btnSleep45 = findViewById(R.id.btnSleep45)
        btnSleep60 = findViewById(R.id.btnSleep60)
        switchSleepTimerFade = findViewById(R.id.switchSleepTimerFade)

        btnQuietStartTime = findViewById(R.id.btnQuietStartTime)
        btnQuietEndTime = findViewById(R.id.btnQuietEndTime)
        spinnerQuietPreset = findViewById(R.id.spinnerQuietPreset)
        spinnerDndPreset = findViewById(R.id.spinnerDndPreset)
        btnAddPerAppRule = findViewById(R.id.btnAddPerAppRule)
        perAppRulesContainer = findViewById(R.id.perAppRulesContainer)

        btnDisplayMinimal = findViewById(R.id.btnDisplayMinimal)
        btnDisplayBadge = findViewById(R.id.btnDisplayBadge)
        btnStreamMusic = findViewById(R.id.btnStreamMusic)
        btnStreamRing = findViewById(R.id.btnStreamRing)
        btnStreamAlarm = findViewById(R.id.btnStreamAlarm)
        btnStreamVoice = findViewById(R.id.btnStreamVoice)
        btnStep1 = findViewById(R.id.btnStep1)
        btnStep2 = findViewById(R.id.btnStep2)
        btnStep3 = findViewById(R.id.btnStep3)
        btnStep5 = findViewById(R.id.btnStep5)
        btnHapticOff = findViewById(R.id.btnHapticOff)
        btnHapticLight = findViewById(R.id.btnHapticLight)
        btnHapticMedium = findViewById(R.id.btnHapticMedium)
        btnHapticStrong = findViewById(R.id.btnHapticStrong)
        btnTapStepVolume = findViewById(R.id.btnTapStepVolume)
        btnTapOpenPanel = findViewById(R.id.btnTapOpenPanel)
        btnIconArrows = findViewById(R.id.btnIconArrows)
        btnIconSpeaker = findViewById(R.id.btnIconSpeaker)
        btnIconBars = findViewById(R.id.btnIconBars)
        btnIconDot = findViewById(R.id.btnIconDot)
        btnIconNone = findViewById(R.id.btnIconNone)
        btnDimOff = findViewById(R.id.btnDimOff)
        btnDim3s = findViewById(R.id.btnDim3s)
        btnDim5s = findViewById(R.id.btnDim5s)
        btnDim10s = findViewById(R.id.btnDim10s)
        seekBarMaxLimit = findViewById(R.id.seekBarMaxLimit)
        tvMaxLimitValue = findViewById(R.id.tvMaxLimitValue)
        seekBarWidth = findViewById(R.id.seekBarWidth)
        seekBarHeight = findViewById(R.id.seekBarHeight)
        seekBarTransparency = findViewById(R.id.seekBarTransparency)
        seekBarDimOpacity = findViewById(R.id.seekBarDimOpacity)
        tvWidthValue = findViewById(R.id.tvWidthValue)
        tvHeightValue = findViewById(R.id.tvHeightValue)
        tvTransparencyValue = findViewById(R.id.tvTransparencyValue)
        tvDimOpacityValue = findViewById(R.id.tvDimOpacityValue)

        viewColorPreview = findViewById(R.id.viewColorPreview)
        tvColorHex = findViewById(R.id.tvColorHex)
        seekBarRed = findViewById(R.id.seekBarRed)
        seekBarGreen = findViewById(R.id.seekBarGreen)
        seekBarBlue = findViewById(R.id.seekBarBlue)

        tvCurrentOrientation = findViewById(R.id.tvCurrentOrientation)
        btnTargetPortrait = findViewById(R.id.btnTargetPortrait)
        btnTargetLandscape = findViewById(R.id.btnTargetLandscape)
        previewScreenFrame = findViewById(R.id.previewScreenFrame)
        previewSafeZoneBox = findViewById(R.id.previewSafeZoneBox)
        previewBrightnessDot = findViewById(R.id.previewBrightnessDot)
        previewDot = findViewById(R.id.previewDot)
        tvPreviewHint = findViewById(R.id.tvPreviewHint)
        tvPosXLabel = findViewById(R.id.tvPosXLabel)
        tvPosYLabel = findViewById(R.id.tvPosYLabel)
        btnSideLeft = findViewById(R.id.btnSideLeft)
        btnSideRight = findViewById(R.id.btnSideRight)
        seekBarPosY = findViewById(R.id.seekBarPosY)
        tvSavedPositions = findViewById(R.id.tvSavedPositions)

        tvRedValue = findViewById(R.id.tvRedValue)
        tvGreenValue = findViewById(R.id.tvGreenValue)
        tvBlueValue = findViewById(R.id.tvBlueValue)
        rowSheetBtRules = findViewById(R.id.rowSheetBtRules)
        tvScentBtRules = findViewById(R.id.tvScentBtRules)
        sheetContentBtRules = findViewById(R.id.sheetContentBtRules)
        rowSheetAppExclusionsFromHandle = findViewById(R.id.rowSheetAppExclusionsFromHandle)
        tvScentAppExclusionsHandle = findViewById(R.id.tvScentAppExclusionsHandle)
        rowSheetAdvHandle = findViewById(R.id.rowSheetAdvHandle)
        tvScentAdvHandle = findViewById(R.id.tvScentAdvHandle)
        sheetContentAdvHandle = findViewById(R.id.sheetContentAdvHandle)
        rowSheetAdvOrbs = findViewById(R.id.rowSheetAdvOrbs)
        tvScentAdvOrbs = findViewById(R.id.tvScentAdvOrbs)
        sheetContentAdvOrbs = findViewById(R.id.sheetContentAdvOrbs)
        rowSheetEq = findViewById(R.id.rowSheetEq)
        tvScentEq = findViewById(R.id.tvScentEq)
        sheetContentEq = findViewById(R.id.sheetContentEq)
        rowSheetClipboardVault = findViewById(R.id.rowSheetClipboardVault)
        tvScentClipboard = findViewById(R.id.tvScentClipboard)
        sheetContentClipboard = findViewById(R.id.sheetContentClipboard)
        rowSheetAssistiveMenu = findViewById(R.id.rowSheetAssistiveMenu)
        tvScentAssistive = findViewById(R.id.tvScentAssistive)
        sheetContentAssistive = findViewById(R.id.sheetContentAssistive)
        rowSheetPerAppRules = findViewById(R.id.rowSheetPerAppRules)
        tvScentPerAppRules = findViewById(R.id.tvScentPerAppRules)
        sheetContentPerAppRules = findViewById(R.id.sheetContentPerAppRules)
        rowSheetBackupRestore = findViewById(R.id.rowSheetBackupRestore)
        tvScentBackup = findViewById(R.id.tvScentBackup)
        sheetContentBackup = findViewById(R.id.sheetContentBackup)
        btnResetAllDefaults = findViewById(R.id.btnResetAllDefaults)
    }

    private fun applySystemBarTheme(dark: Boolean) {
        val barColor = FerriteThemeTokens.BG_CANVAS
        window.decorView.setBackgroundColor(barColor)
        if (::mainRootLayout.isInitialized) {
            mainRootLayout.setBackgroundColor(Color.TRANSPARENT)
        }
        @Suppress("DEPRECATION")
        window.statusBarColor = barColor
        @Suppress("DEPRECATION")
        window.navigationBarColor = barColor
        WindowCompat.getInsetsController(window, window.decorView)?.apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
    }

    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private fun skinViewTree(root: View, dark: Boolean) {
        if (root === slideChat || root === modelsHostContainer || root === systemToolsHostContainer || root === zArchiverHostContainer) return

        when (root.tag) {
            "amoled_card" -> {
                val pL = root.paddingLeft
                val pT = root.paddingTop
                val pR = root.paddingRight
                val pB = root.paddingBottom
                root.background = FerriteThemeTokens.glassCardDrawable(
                    density = resources.displayMetrics.density,
                    radiusDp = FerriteThemeTokens.RADIUS_CARD_DP,
                    denseForReading = false,
                    purpleBias = false
                )
                root.setPadding(pL, pT, pR, pB)
            }
            "amoled_subcard" -> {
                val pL = root.paddingLeft
                val pT = root.paddingTop
                val pR = root.paddingRight
                val pB = root.paddingBottom
                root.background = makePillDrawable(
                    fillHex = if (dark) "#16161D" else "#F1F5F9",
                    strokeHex = if (dark) "#16161D" else "#CBD5E1",
                    strokeWidthDp = 1,
                    radiusDp = 12f
                )
                root.setPadding(pL, pT, pR, pB)
            }
            "drilldown_row" -> {
                val pL = root.paddingLeft
                val pT = root.paddingTop
                val pR = root.paddingRight
                val pB = root.paddingBottom
                root.background = makePillDrawable(
                    fillHex = if (dark) "#16161D" else "#F1F5F9",
                    strokeHex = if (dark) "#1E1E26" else "#E2E8F0",
                    strokeWidthDp = 1,
                    radiusDp = 12f
                )
                root.setPadding(pL, pT, pR, pB)
            }
            "stepper_btn" -> {
                root.background = makePillDrawable(
                    fillHex = if (dark) "#16161D" else "#F1F5F9",
                    strokeHex = if (dark) "#262D40" else "#CBD5E1",
                    strokeWidthDp = 1,
                    radiusDp = 10f
                )
                if (root is TextView) {
                    root.setTextColor(Color.parseColor(if (dark) "#F2F2F5" else "#0F172A"))
                }
            }
            "muted_destructive" -> {
                root.background = makePillDrawable(
                    fillHex = if (dark) "#16161D" else "#FEF2F2",
                    strokeHex = if (dark) "#3B1D24" else "#FECACA",
                    strokeWidthDp = 1,
                    radiusDp = 12f
                )
                if (root is TextView) {
                    root.setTextColor(Color.parseColor(if (dark) "#FB7185" else "#B91C1C"))
                }
            }
        }

        when (root) {
            is Switch -> {
                val onHex = when (root.id) {
                    R.id.switchAiAllowAutomation -> "#10B981"
                    R.id.switchSmartShotEnabled,
                    R.id.switchOrbAnimAwake,
                    R.id.switchOrbAutoFade,
                    R.id.switchAiAutoReadScreen,
                    R.id.switchAiAutoSpeak -> "#7C3AED"
                    else -> "#0891B2"
                }
                val trackOn = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dpF(12f)
                    setSize(dpI(44), dpI(24))
                    setColor(Color.parseColor(onHex))
                }
                val trackOff = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dpF(12f)
                    setSize(dpI(44), dpI(24))
                    setColor(Color.parseColor(if (dark) "#1E1E26" else "#CBD5E1"))
                }
                val trackStates = StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_checked), trackOn)
                    addState(intArrayOf(), trackOff)
                }
                val thumbCircle = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setSize(dpI(18), dpI(18))
                    setColor(Color.WHITE)
                }
                root.trackDrawable = trackStates
                root.thumbDrawable = InsetDrawable(thumbCircle, dpI(3))
                root.showText = false
                root.switchMinWidth = dpI(44)
                val hasText = !root.text.isNullOrEmpty()
                root.thumbTextPadding = if (hasText) dpI(10) else 0
                root.switchPadding = if (hasText) dpI(12) else 0
                if (hasText) {
                    root.minHeight = dpI(48)
                    root.setPadding(root.paddingLeft, dpI(8), root.paddingRight, dpI(8))
                }
            }
            is SeekBar -> {
                val accentHex = when (root.id) {
                    R.id.seekBarRed -> "#EF4444"
                    R.id.seekBarGreen -> "#22C55E"
                    R.id.seekBarBlue -> "#3B82F6"
                    else -> "#0891B2"
                }
                val trackBg = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dpF(3f)
                    setColor(Color.parseColor(if (dark) "#1E1E26" else "#CBD5E1"))
                }
                val progressFill = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dpF(3f)
                    setColor(Color.parseColor(accentHex))
                }
                val progressClip = ClipDrawable(progressFill, Gravity.START, ClipDrawable.HORIZONTAL)
                progressClip.level = if (root.max > 0) {
                    ((root.progress.toLong() * 10000L) / root.max).toInt().coerceIn(0, 10000)
                } else {
                    0
                }
                val layer = LayerDrawable(arrayOf(trackBg, progressClip)).apply {
                    setId(0, android.R.id.background)
                    setId(1, android.R.id.progress)
                    setLayerGravity(0, Gravity.CENTER_VERTICAL)
                    setLayerGravity(1, Gravity.CENTER_VERTICAL)
                    setLayerHeight(0, dpI(5))
                    setLayerHeight(1, dpI(5))
                }
                root.progressDrawable = layer
                root.thumb = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setSize(dpI(18), dpI(18))
                    setColor(Color.parseColor(accentHex))
                    setStroke(dpI(2), Color.WHITE)
                }
                root.thumbOffset = dpI(9)
                root.splitTrack = false
                root.setPadding(dpI(10), dpI(6), dpI(10), dpI(6))
            }
            is Spinner -> {
                val pL = root.paddingLeft
                val pT = root.paddingTop
                val pR = root.paddingRight
                val pB = root.paddingBottom
                root.background = makePillDrawable(
                    fillHex = if (dark) "#16161D" else "#F8FAFC",
                    strokeHex = if (dark) "#1E1E26" else "#CBD5E1",
                    strokeWidthDp = 1,
                    radiusDp = 12f
                )
                root.minimumHeight = dpI(48)
                root.setPadding(max(pL, dpI(12)), pT, max(pR, dpI(12)), pB)
            }
        }

        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                skinViewTree(root.getChildAt(i), dark)
            }
        }
    }

    private fun styleSegmentedPill(
        btn: TextView,
        selected: Boolean,
        activeFillHex: String = "#1D4ED8",
        activeStrokeHex: String = "#0891B2",
        radiusDp: Float = 12f
    ) {
        val dark = isDarkModeActive()
        val resolvedActiveFill = if (activeFillHex == "#2563EB") "#1D4ED8" else activeFillHex
        val resolvedActiveStroke = if (activeStrokeHex == "#3B82F6") "#0891B2" else activeStrokeHex
        btn.background = makePillDrawable(
            fillHex = if (selected) resolvedActiveFill else if (dark) "#16161D" else "#F1F5F9",
            strokeHex = if (selected) resolvedActiveStroke else if (dark) "#1E1E26" else "#CBD5E1",
            strokeWidthDp = 1,
            radiusDp = max(radiusDp, 12f)
        )
        btn.setTextColor(
            if (selected) Color.WHITE
            else Color.parseColor(if (dark) "#F2F2F5" else "#334155")
        )
    }

    private fun updateDisplayModeButtonsUi() {
        if (!::btnDisplayMinimal.isInitialized) return
        val mode = prefs.getString(
            FloatingVolumeService.KEY_DISPLAY_MODE,
            FloatingVolumeService.DEFAULT_DISPLAY_MODE
        ) ?: FloatingVolumeService.DEFAULT_DISPLAY_MODE
        val isBadge = mode == FloatingVolumeService.DISPLAY_PERCENT_BADGE
        styleSegmentedPill(btnDisplayMinimal, !isBadge, "#2563EB", "#3B82F6", 8f)
        styleSegmentedPill(btnDisplayBadge, isBadge, "#2563EB", "#3B82F6", 8f)
    }

    private fun updateSingleTapButtonsUi() {
        if (!::btnTapStepVolume.isInitialized) return
        val tap = prefs.getString(
            FloatingVolumeService.KEY_SINGLE_TAP_BEHAVIOR,
            FloatingVolumeService.DEFAULT_SINGLE_TAP_BEHAVIOR
        ) ?: FloatingVolumeService.DEFAULT_SINGLE_TAP_BEHAVIOR
        val opensPanel = tap == FloatingVolumeService.SINGLE_TAP_OPEN_PANEL
        styleSegmentedPill(btnTapStepVolume, !opensPanel, "#2563EB", "#3B82F6", 8f)
        styleSegmentedPill(btnTapOpenPanel, opensPanel, "#2563EB", "#3B82F6", 8f)
    }

    private fun updateHandleIconStyleButtonsUi() {
        if (!::btnIconArrows.isInitialized) return
        val iconStyle = prefs.getString(
            FloatingVolumeService.KEY_HANDLE_ICON_STYLE,
            FloatingVolumeService.DEFAULT_HANDLE_ICON_STYLE
        ) ?: FloatingVolumeService.DEFAULT_HANDLE_ICON_STYLE
        val pairs = listOf(
            btnIconArrows to FloatingVolumeService.ICON_STYLE_ARROWS,
            btnIconSpeaker to FloatingVolumeService.ICON_STYLE_SPEAKER,
            btnIconBars to FloatingVolumeService.ICON_STYLE_BARS,
            btnIconDot to FloatingVolumeService.ICON_STYLE_DOT,
            btnIconNone to FloatingVolumeService.ICON_STYLE_NONE
        )
        pairs.forEach { (btn, key) ->
            styleSegmentedPill(btn, iconStyle == key, "#2563EB", "#3B82F6", 8f)
        }
    }

    private fun updateAutoDimButtonsUi() {
        if (!::btnDimOff.isInitialized) return
        val dimSec = prefs.getInt(
            FloatingVolumeService.KEY_AUTO_DIM_SEC,
            FloatingVolumeService.DEFAULT_AUTO_DIM_SEC
        )
        listOf(
            btnDimOff to 0,
            btnDim3s to 3,
            btnDim5s to 5,
            btnDim10s to 10
        ).forEach { (btn, sec) ->
            styleSegmentedPill(btn, dimSec == sec, "#2563EB", "#3B82F6", 8f)
        }
    }

    private fun updateBrightSideButtonsUi() {
        if (!::btnBrightLeft.isInitialized) return
        val isLand = orientTargetLandscape
        val (maxBX, _) = getMaxBrightnessBoundsForOrientation(isLand)
        val (safeMinBX, safeMaxBX) = getSafeXRangeForOrientation(isLand, maxBX)
        val rawBX = if (isLand) {
            prefs.getInt(FloatingVolumeService.KEY_BRIGHTNESS_POS_X_LANDSCAPE, safeMaxBX)
        } else {
            prefs.getInt(FloatingVolumeService.KEY_BRIGHTNESS_POS_X_PORTRAIT, safeMinBX)
        }
        val bIsLeft = rawBX <= (safeMinBX + safeMaxBX) / 2
        styleSegmentedPill(btnBrightLeft, bIsLeft, "#2563EB", "#3B82F6", 8f)
        styleSegmentedPill(btnBrightRight, !bIsLeft, "#2563EB", "#3B82F6", 8f)
    }

    private fun updateOrientTargetButtonsUi() {
        if (!::btnTargetPortrait.isInitialized) return
        styleSegmentedPill(btnTargetPortrait, !orientTargetLandscape, "#2563EB", "#3B82F6", 8f)
        styleSegmentedPill(btnTargetLandscape, orientTargetLandscape, "#2563EB", "#3B82F6", 8f)
    }

    private fun updateDockedSideButtonsUi() {
        if (!::btnSideLeft.isInitialized) return
        styleSegmentedPill(btnSideLeft, dockedSideLeft, "#2563EB", "#3B82F6", 8f)
        styleSegmentedPill(btnSideRight, !dockedSideLeft, "#2563EB", "#3B82F6", 8f)
    }

    private fun updateSmartShotModeButtonsUi() {
        if (!::btnShotModeRect.isInitialized) return
        val savedMode = prefs.getString(
            SmartScreenshotController.KEY_DEFAULT_MODE,
            SmartScreenshotController.DEFAULT_MODE
        ) ?: SmartScreenshotController.DEFAULT_MODE
        listOf(
            btnShotModeRect to SmartScreenshotController.MODE_RECT,
            btnShotModeOval to SmartScreenshotController.MODE_OVAL,
            btnShotModeLasso to SmartScreenshotController.MODE_LASSO,
            btnShotModePolygon to SmartScreenshotController.MODE_POLYGON,
            btnShotModeMulti to SmartScreenshotController.MODE_MULTI
        ).forEach { (btn, modeId) ->
            styleSegmentedPill(btn, savedMode == modeId, "#7C3AED", "#8B5CF6", 8f)
        }
    }

    private fun updateShotTimeoutButtonsUi() {
        if (!::btnShotTimeout5.isInitialized) return
        val savedMins = prefs.getInt(
            SmartScreenshotController.KEY_PROJECTION_TIMEOUT_MIN,
            SmartScreenshotController.DEFAULT_PROJECTION_TIMEOUT_MIN
        )
        listOf(
            btnShotTimeout5 to 5,
            btnShotTimeout10 to 10,
            btnShotTimeout15 to 15,
            btnShotTimeout30 to 30
        ).forEach { (btn, mins) ->
            styleSegmentedPill(btn, savedMins == mins, "#7C3AED", "#8B5CF6", 8f)
        }
    }

    private fun updateSleepDurationButtonsUi() {
        if (!::btnSleep15.isInitialized) return
        val sleepMin = prefs.getInt(
            FloatingVolumeService.KEY_SLEEP_TIMER_MINUTES,
            FloatingVolumeService.DEFAULT_SLEEP_TIMER_MINUTES
        )
        listOf(
            btnSleep15 to 15,
            btnSleep30 to 30,
            btnSleep45 to 45,
            btnSleep60 to 60
        ).forEach { (btn, mins) ->
            styleSegmentedPill(btn, sleepMin == mins, "#2563EB", "#3B82F6", 8f)
        }
    }

    private fun updateStreamButtonsUi() {
        if (!::btnStreamMusic.isInitialized) return
        val stream = prefs.getString(
            FloatingVolumeService.KEY_AUDIO_STREAM,
            FloatingVolumeService.DEFAULT_STREAM
        ) ?: FloatingVolumeService.DEFAULT_STREAM
        listOf(
            btnStreamMusic to FloatingVolumeService.STREAM_MUSIC,
            btnStreamRing to FloatingVolumeService.STREAM_RING,
            btnStreamAlarm to FloatingVolumeService.STREAM_ALARM,
            btnStreamVoice to FloatingVolumeService.STREAM_VOICE
        ).forEach { (btn, key) ->
            styleSegmentedPill(btn, stream == key, "#2563EB", "#3B82F6", 8f)
        }
    }

    private fun updateStepSizeButtonsUi() {
        if (!::btnStep1.isInitialized) return
        val step = prefs.getInt(
            FloatingVolumeService.KEY_VOLUME_STEP,
            FloatingVolumeService.DEFAULT_VOLUME_STEP
        )
        listOf(
            btnStep1 to 1,
            btnStep2 to 2,
            btnStep3 to 3,
            btnStep5 to 5
        ).forEach { (btn, v) ->
            styleSegmentedPill(btn, step == v, "#2563EB", "#3B82F6", 8f)
        }
    }

    private fun updateHapticStrengthButtonsUi() {
        if (!::btnHapticMedium.isInitialized) return
        val strength = prefs.getString(
            FloatingVolumeService.KEY_HAPTIC_STRENGTH,
            FloatingVolumeService.DEFAULT_HAPTIC_STRENGTH
        ) ?: FloatingVolumeService.DEFAULT_HAPTIC_STRENGTH
        listOf(
            btnHapticOff to FloatingVolumeService.HAPTIC_OFF,
            btnHapticLight to FloatingVolumeService.HAPTIC_LIGHT,
            btnHapticMedium to FloatingVolumeService.HAPTIC_MEDIUM,
            btnHapticStrong to FloatingVolumeService.HAPTIC_STRONG
        ).forEach { (btn, key) ->
            styleSegmentedPill(btn, strength == key, "#2563EB", "#3B82F6", 8f)
        }
    }

    private fun refreshAllSegmentedPills() {
        if (::btnDeviceOff.isInitialized) {
            val deviceMode = prefs.getString(
                FloatingVolumeService.KEY_AUDIO_DEVICE_MODE,
                FloatingVolumeService.DEFAULT_AUDIO_DEVICE_MODE
            ) ?: FloatingVolumeService.DEVICE_MODE_OFF
            updateAudioDeviceModeUi(deviceMode)
        }
        updateDisplayModeButtonsUi()
        updateSingleTapButtonsUi()
        updateHandleIconStyleButtonsUi()
        updateAutoDimButtonsUi()
        updateBrightSideButtonsUi()
        updateOrientTargetButtonsUi()
        updateDockedSideButtonsUi()
        updateOrbProviderButtonsUi()
        updateOrbSkinButtonsUi()
        updateOrbReactivityButtonsUi()
        updateOrbFadeDelayButtonsUi()
        updateOrbShrinkButtonsUi()
        updateOrbTapModeButtonsUi()
        updateOrbColorModeButtonsUi()
        updateOrbColorSwatchesUi()
        updateBrightColorSwatchesUi()
        updateSmartShotModeButtonsUi()
        updateShotTimeoutButtonsUi()
        updatePanelSkinSelectorUi()
        updateSleepDurationButtonsUi()
        updateStreamButtonsUi()
        updateStepSizeButtonsUi()
        updateHapticStrengthButtonsUi()
        refreshSlimeEvolutionUi()
    }

    private fun refreshSlimeEvolutionUi() {
        if (!::slimeEvolutionManager.isInitialized || !::btnSlimeFormPlayful.isInitialized) return
        val activeForm = slimeEvolutionManager.getActiveForm()
        tvSlimeEvolutionSummary.text = slimeEvolutionManager.getProgressSummary()
        progressSlimeEvolution.progress = slimeEvolutionManager.getProgressPercent()

        val l2Open = slimeEvolutionManager.isUnlocked(SlimeEvolutionManager.SlimeForm.UTILITY_L2)
        val l3Open = slimeEvolutionManager.isUnlocked(SlimeEvolutionManager.SlimeForm.ANIME_L3)
        btnSlimeFormPlayful.text = "Lv.1 Playful"
        btnSlimeFormUtility.text = if (l2Open) "Lv.2 Utility" else "🔒 Lv.2 Utility"
        btnSlimeFormAnime.text = if (l3Open) "Lv.3 Anime" else "🔒 Lv.3 Anime"

        styleSegmentedPill(btnSlimeFormPlayful, activeForm == SlimeEvolutionManager.SlimeForm.PLAYFUL_L1, "#00B8D4", "#00E5FF", 9f)
        styleSegmentedPill(btnSlimeFormUtility, activeForm == SlimeEvolutionManager.SlimeForm.UTILITY_L2, "#0284C7", "#38BDF8", 9f)
        styleSegmentedPill(btnSlimeFormAnime, activeForm == SlimeEvolutionManager.SlimeForm.ANIME_L3, "#7C3AED", "#A78BFA", 9f)
        btnSlimeFormUtility.alpha = if (l2Open) 1f else 0.55f
        btnSlimeFormAnime.alpha = if (l3Open) 1f else 0.55f

        val prevSync = syncingViews
        syncingViews = true
        switchSlimePokeQuips.isChecked = slimeEvolutionManager.isPokeQuipsEnabled()
        switchSlimeUnlockAll.isChecked = slimeEvolutionManager.isUnlockAllEnabled()
        syncingViews = prevSync
    }

    private fun updateOrbProviderButtonsUi() {
        if (!::btnOrbProviderLens.isInitialized) return
        val activeProvider = prefs.getString(
            LocalAiAgentController.KEY_SEARCH_PROVIDER,
            LocalAiAgentController.DEFAULT_SEARCH_PROVIDER
        ) ?: LocalAiAgentController.DEFAULT_SEARCH_PROVIDER
        listOf(
            btnOrbProviderLens to LocalAiAgentController.PROVIDER_GOOGLE_LENS,
            btnOrbProviderOffline to LocalAiAgentController.PROVIDER_OFFLINE_ONLY
        ).forEach { (btn, providerId) ->
            styleSegmentedPill(btn, activeProvider == providerId, "#7C3AED", "#8B5CF6", 9f)
        }
    }

    private fun updateOrbSkinButtonsUi() {
        updateAgentCategoryAndSkinUi()
    }

    private fun updateAgentCategoryAndSkinUi() {
        if (!::btnAgentCatOrbs.isInitialized) return
        val activeSkin = prefs.getString(
            LocalAiAgentController.KEY_AI_ORB_SKIN,
            LocalAiAgentController.DEFAULT_ORB_SKIN
        ) ?: LocalAiAgentController.DEFAULT_ORB_SKIN
        val isPersonality = AgentCompanionRegistry.isPersonality(activeSkin)
        if (AgentCompanionRegistry.isOrb(activeSkin)) {
            lastOrbSubSkin = activeSkin
        }
        styleSegmentedPill(btnAgentCatOrbs, !isPersonality, "#7C3AED", "#8B5CF6", 9f)
        styleSegmentedPill(btnAgentCatPersonality, isPersonality, "#7C3AED", "#8B5CF6", 9f)
        layoutOrbSkinsRow.visibility = if (!isPersonality) View.VISIBLE else View.GONE
        layoutPersonalitySkinsRow.visibility = if (isPersonality) View.VISIBLE else View.GONE
        listOf(
            btnOrbSkinClassic to LocalAiAgentController.SKIN_CLASSIC,
            btnOrbSkinCyber to LocalAiAgentController.SKIN_CYBER_RING,
            btnOrbSkinPlasma to LocalAiAgentController.SKIN_PLASMA,
            btnOrbSkinSlime to LocalAiAgentController.SKIN_SLIME
        ).forEach { (btn, skinId) ->
            styleSegmentedPill(btn, activeSkin == skinId, "#0284C7", "#38BDF8", 8f)
        }
    }

    private fun updateOrbReactivityButtonsUi() {
        if (!::btnOrbReactBalanced.isInitialized) return
        val active = prefs.getString(
            LocalAiAgentController.KEY_AI_ORB_REACTIVITY,
            LocalAiAgentController.DEFAULT_ORB_REACTIVITY
        ) ?: LocalAiAgentController.DEFAULT_ORB_REACTIVITY
        listOf(
            btnOrbReactCalm to LocalAiAgentController.REACTIVITY_CALM,
            btnOrbReactBalanced to LocalAiAgentController.REACTIVITY_BALANCED,
            btnOrbReactLively to LocalAiAgentController.REACTIVITY_LIVELY
        ).forEach { (btn, reactId) ->
            styleSegmentedPill(btn, active == reactId, "#7C3AED", "#8B5CF6", 8f)
        }
    }

    private fun updateOrbFadeDelayButtonsUi() {
        if (!::btnOrbFade2m.isInitialized) return
        val activeMin = prefs.getInt(
            LocalAiAgentController.KEY_AI_ORB_FADE_DELAY_MIN,
            LocalAiAgentController.DEFAULT_ORB_FADE_DELAY_MIN
        )
        listOf(
            btnOrbFade2m to 2,
            btnOrbFade5m to 5,
            btnOrbFade10m to 10
        ).forEach { (btn, mins) ->
            styleSegmentedPill(btn, activeMin == mins, "#0284C7", "#38BDF8", 8f)
        }
    }

    private fun updateOrbShrinkButtonsUi() {
        if (!::btnOrbShrink10.isInitialized) return
        val activePct = prefs.getInt(
            LocalAiAgentController.KEY_AI_ORB_SHRINK_PCT,
            LocalAiAgentController.DEFAULT_ORB_SHRINK_PCT
        )
        listOf(
            btnOrbShrink5 to 5,
            btnOrbShrink10 to 10,
            btnOrbShrink15 to 15
        ).forEach { (btn, pct) ->
            styleSegmentedPill(btn, activePct == pct, "#0284C7", "#38BDF8", 8f)
        }
    }

    private fun updateOrbTapModeButtonsUi() {
        if (!::btnOrbTapDock.isInitialized) return
        val activeMode = prefs.getString(
            LocalAiAgentController.KEY_AI_TAP_MODE,
            LocalAiAgentController.DEFAULT_TAP_MODE
        ) ?: LocalAiAgentController.DEFAULT_TAP_MODE
        listOf(
            btnOrbTapDock to LocalAiAgentController.TAP_MODE_TOOL_DOCK,
            btnOrbTapCircle to LocalAiAgentController.TAP_MODE_CIRCLE_SEARCH,
            btnOrbTapCard to LocalAiAgentController.TAP_MODE_CHAT_CARD
        ).forEach { (btn, modeId) ->
            styleSegmentedPill(btn, activeMode == modeId, "#7C3AED", "#8B5CF6", 8f)
        }
    }

    private fun updateOrbColorModeButtonsUi() {
        if (!::btnOrbColorModeSingle.isInitialized) return
        val activeMode = prefs.getString(
            LocalAiAgentController.KEY_AI_ORB_COLOR_MODE,
            LocalAiAgentController.DEFAULT_ORB_COLOR_MODE
        ) ?: LocalAiAgentController.DEFAULT_ORB_COLOR_MODE
        listOf(
            btnOrbColorModeSingle to LocalAiAgentController.COLOR_MODE_SINGLE,
            btnOrbColorModeRgb to LocalAiAgentController.COLOR_MODE_RGB
        ).forEach { (btn, modeId) ->
            styleSegmentedPill(btn, activeMode == modeId, "#7C3AED", "#8B5CF6", 9f)
        }
    }

    private fun updateOrbColorSwatchesUi() {
        if (!::btnOrbColorSky.isInitialized) return
        val dark = isDarkModeActive()
        val activeHex = (prefs.getString(
            LocalAiAgentController.KEY_AI_ORB_COLOR,
            LocalAiAgentController.DEFAULT_ORB_COLOR
        ) ?: LocalAiAgentController.DEFAULT_ORB_COLOR).uppercase()
        val activeMode = prefs.getString(
            LocalAiAgentController.KEY_AI_ORB_COLOR_MODE,
            LocalAiAgentController.DEFAULT_ORB_COLOR_MODE
        ) ?: LocalAiAgentController.DEFAULT_ORB_COLOR_MODE
        val ringColor = Color.parseColor(if (dark) "#FFFFFF" else "#0F172A")
        val subtleBorder = Color.parseColor(if (dark) "#262D40" else "#CBD5E1")
        listOf(
            btnOrbColorSky to "#38BDF8",
            btnOrbColorViolet to "#8B5CF6",
            btnOrbColorEmerald to "#10B981",
            btnOrbColorRose to "#F43F5E",
            btnOrbColorAmber to "#F59E0B"
        ).forEach { (btn, hex) ->
            val selected = activeMode == LocalAiAgentController.COLOR_MODE_SINGLE && activeHex == hex
            btn.text = ""
            btn.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor(hex))
                setStroke(dpI(if (selected) 2 else 1), if (selected) ringColor else subtleBorder)
            }
        }
        val previewColor = try {
            Color.parseColor(activeHex)
        } catch (_: Exception) {
            Color.parseColor("#38BDF8")
        }
        viewOrbColorPreview.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(5f)
            setColor(previewColor)
            setStroke(dpI(1), Color.parseColor(if (dark) "#475569" else "#94A3B8"))
        }
        tvOrbColorHexValue.text = activeHex
    }

    private fun updateHandleColorSwatchesUi(activeColorInt: Int) {
        val dark = isDarkModeActive()
        val ringColor = Color.parseColor(if (dark) "#FFFFFF" else "#0F172A")
        val subtleBorder = Color.parseColor(if (dark) "#262D40" else "#CBD5E1")
        listOf(
            R.id.btnColorBlue to Color.parseColor("#2563EB"),
            R.id.btnColorEmerald to Color.parseColor("#10B981"),
            R.id.btnColorAmber to Color.parseColor("#F59E0B"),
            R.id.btnColorRose to Color.parseColor("#E11D48"),
            R.id.btnColorCyan to Color.parseColor("#06B6D4"),
            R.id.btnColorWhite to Color.parseColor("#F8FAFC")
        ).forEach { (btnId, swatchColor) ->
            val btn = findViewById<Button>(btnId)
            val selected = (activeColorInt and 0x00FFFFFF) == (swatchColor and 0x00FFFFFF)
            btn.text = ""
            btn.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(swatchColor)
                setStroke(dpI(if (selected) 2 else 1), if (selected) ringColor else subtleBorder)
            }
        }
    }

    private fun updateBrightColorSwatchesUi() {
        val dark = isDarkModeActive()
        val activeColorInt = prefs.getInt(
            FloatingVolumeService.KEY_BRIGHTNESS_COLOR,
            Color.parseColor("#F59E0B")
        )
        val ringColor = Color.parseColor(if (dark) "#FFFFFF" else "#0F172A")
        val subtleBorder = Color.parseColor(if (dark) "#262D40" else "#CBD5E1")
        listOf(
            R.id.btnBrightAmber to Color.parseColor("#F59E0B"),
            R.id.btnBrightCyan to Color.parseColor("#06B6D4"),
            R.id.btnBrightEmerald to Color.parseColor("#10B981"),
            R.id.btnBrightWhite to Color.parseColor("#F8FAFC")
        ).forEach { (btnId, swatchColor) ->
            val btn = findViewById<Button>(btnId)
            val selected = (activeColorInt and 0x00FFFFFF) == (swatchColor and 0x00FFFFFF)
            btn.text = ""
            btn.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(swatchColor)
                setStroke(dpI(if (selected) 2 else 1), if (selected) ringColor else subtleBorder)
            }
        }
    }

    private fun applyThemeAwareButtonSkins(forceSkin: Boolean = false) {
        val dark = isDarkModeActive()
        applySystemBarTheme(dark)
        if (forceSkin || lastSkinnedDarkTheme != dark) {
            skinViewTree(mainRootLayout, dark)
            lastSkinnedDarkTheme = dark
        }
        asmPanelController?.refreshTheme()
        appStorageManagerController?.applyTheme(dark)
        homeDashboardController?.applyTheme(dark)
        customizeTabController?.applyTheme(dark)
        moreTabController?.applyTheme(dark)
        androidToolboxController?.applyTheme(dark)
        dataExportHubController?.applyTheme(dark)
        systemToolsController?.applyTheme(dark)
        zArchiverController?.applyTheme(dark)
        lockSettingsSheet?.applyTheme(dark)
        FerriteDialogCompat.repaintOpenDialogs(dark)

        layoutActivityHeader.setBackgroundColor(Color.TRANSPARENT)
        headerHairlineDivider.setBackgroundColor(FerriteThemeTokens.STROKE_DIVIDER)
        updateHeaderServicePill()
        refreshAppLockBadge()
        refreshGameHubHeaderUi()
        refreshHeaderTelemetry()

        val btnText = Color.parseColor(if (dark) "#E2E8F0" else "#0F172A")

        btnEditPresets.background = makePillDrawable(
            fillHex = if (presetEditorExpanded) "#2563EB" else if (dark) "#131620" else "#F1F5F9",
            strokeHex = if (presetEditorExpanded) "#3B82F6" else if (dark) "#262D40" else "#CBD5E1",
            radiusDp = 8f
        )
        btnEditPresets.setTextColor(
            if (presetEditorExpanded) Color.WHITE
            else Color.parseColor(if (dark) "#E2E8F0" else "#334155")
        )
        btnEditPresets.text = if (presetEditorExpanded) "Done" else "Edit"

        val statusFill = if (dark) "#131620" else "#F1F5F9"
        val statusStroke = if (dark) "#262D40" else "#CBD5E1"
        layoutPresetStatusRow.background = makePillDrawable(statusFill, statusStroke, radiusDp = 8f)

        cardHomeAccessibilityTip.background = makePillDrawable(
            fillHex = if (dark) "#0B162C" else "#ECFEFF",
            strokeHex = if (dark) "#0891B2" else "#06B6D4",
            radiusDp = 14f
        )
        btnHomeEnableAccessibility.background = makePillDrawable(
            fillHex = "#0891B2",
            strokeHex = "#22D3EE",
            radiusDp = 9f
        )
        btnHomeEnableAccessibility.setTextColor(Color.WHITE)

        val editorCardFill = if (dark) "#131620" else "#F1F5F9"
        val editorCardStroke = if (dark) "#262D40" else "#CBD5E1"
        layoutPresetManage.background = makePillDrawable(editorCardFill, editorCardStroke, radiusDp = 10f)

        val inputFill = if (dark) "#0C0C0E" else "#FFFFFF"
        val inputStroke = if (dark) "#262D40" else "#CBD5E1"
        etEditPresetName.background = makePillDrawable(inputFill, inputStroke, radiusDp = 8f)
        spinnerEditPresetSingleTap.background = makePillDrawable(inputFill, inputStroke, radiusDp = 8f)
        spinnerEditPresetIcon.background = makePillDrawable(inputFill, inputStroke, radiusDp = 8f)
        etEditPresetOpacity.background = makePillDrawable(inputFill, inputStroke, radiusDp = 8f)
        etEditPresetMaxCap.background = makePillDrawable(inputFill, inputStroke, radiusDp = 8f)
        etNewPresetName.background = makePillDrawable(inputFill, inputStroke, radiusDp = 8f)

        btnSaveCurrentToPreset.background = makePillDrawable("#2563EB", "#3B82F6", radiusDp = 8f)
        btnDeletePresetInline.background = makePillDrawable(
            fillHex = if (dark) "#450A0A" else "#FEF2F2",
            strokeHex = "#EF4444",
            radiusDp = 8f
        )
        btnDeletePresetInline.setTextColor(Color.parseColor(if (dark) "#FCA5A5" else "#B91C1C"))
        btnAddPresetInline.background = makePillDrawable("#059669", "#10B981", radiusDp = 10f)
        syncInlinePresetEditorViews(preserveFocusedInputs = true)

        btnAddPerAppRule.background = makePillDrawable("#2563EB", "#3B82F6", radiusDp = 8f)
        btnAddBtDeviceRule.background = makePillDrawable("#2563EB", "#3B82F6", radiusDp = 8f)
        btnConfigureAssistiveActions.background = makePillDrawable(
            fillHex = if (dark) "#131620" else "#FFFFFF",
            strokeHex = if (dark) "#262D40" else "#CBD5E1",
            radiusDp = 10f
        )
        btnConfigureAssistiveActions.setTextColor(btnText)
        btnQuietStartTime.background = makePillDrawable(
            fillHex = if (dark) "#131620" else "#FFFFFF",
            strokeHex = if (dark) "#262D40" else "#CBD5E1",
            radiusDp = 8f
        )
        btnQuietStartTime.setTextColor(btnText)
        btnQuietEndTime.background = makePillDrawable(
            fillHex = if (dark) "#131620" else "#FFFFFF",
            strokeHex = if (dark) "#262D40" else "#CBD5E1",
            radiusDp = 8f
        )
        btnQuietEndTime.setTextColor(btnText)

        btnExportBackup.background = makePillDrawable(
            fillHex = if (dark) "#131620" else "#FFFFFF",
            strokeHex = if (dark) "#262D40" else "#CBD5E1",
            radiusDp = 10f
        )
        btnExportBackup.setTextColor(btnText)
        btnImportBackup.background = makePillDrawable(
            fillHex = if (dark) "#131620" else "#FFFFFF",
            strokeHex = if (dark) "#262D40" else "#CBD5E1",
            radiusDp = 10f
        )
        btnImportBackup.setTextColor(btnText)
        btnUndoBackupRestore.background = makePillDrawable(
            fillHex = if (dark) "#241908" else "#FFFBEB",
            strokeHex = "#F59E0B",
            radiusDp = 10f
        )
        btnUndoBackupRestore.setTextColor(Color.parseColor(if (dark) "#FCD34D" else "#B45309"))
        tvBackupRollbackStatus.setTextColor(Color.parseColor(if (dark) "#9CA3AF" else "#475569"))

        btnAiGoogleSignIn.background = makePillDrawable(
            fillHex = if (dark) "#16161D" else "#FFFFFF",
            strokeHex = if (dark) "#262D40" else "#CBD5E1",
            radiusDp = 12f
        )
        btnAiGoogleSignIn.setTextColor(btnText)

        btnOverlayPermission.background = makePillDrawable("#2563EB", "#3B82F6", radiusDp = 10f)
        btnAutostartPermission.background = makePillDrawable("#0F766E", "#14B8A6", radiusDp = 10f)
        btnWriteSettingsPermission.background = makePillDrawable("#B45309", "#F59E0B", radiusDp = 10f)
        btnUsageAccessPermission.background = makePillDrawable("#4338CA", "#6366F1", radiusDp = 10f)
        btnAccessibilityPermission.background = makePillDrawable("#0E7490", "#06B6D4", radiusDp = 10f)
        btnOpenAppInfoRestricted.background = makePillDrawable("#334155", "#475569", radiusDp = 8f)
        btnAccessibilityBatteryFix.background = makePillDrawable("#0F766E", "#14B8A6", radiusDp = 8f)
        btnMicPermission.background = makePillDrawable("#0284C7", "#38BDF8", radiusDp = 10f)
        btnCameraPermission.background = makePillDrawable("#7C3AED", "#A78BFA", radiusDp = 10f)
        btnBtPermission.background = makePillDrawable("#0E7490", "#06B6D4", radiusDp = 10f)
        btnToggleOemTips.background = makePillDrawable(
            fillHex = if (dark) "#131620" else "#F8FAFC",
            strokeHex = if (dark) "#262D40" else "#CBD5E1",
            radiusDp = 10f
        )
        btnToggleOemTips.setTextColor(btnText)
        layoutOemTipsBody.background = makePillDrawable(
            fillHex = if (dark) "#131620" else "#F1F5F9",
            strokeHex = if (dark) "#262D40" else "#CBD5E1",
            radiusDp = 10f
        )
        btnOpenModelsFromOrb.background = makePillDrawable("#4F46E5", "#6366F1", radiusDp = 10f)
        btnStopCaptureSession.background = makePillDrawable("#B91C1C", "#EF4444", radiusDp = 8f)

        viewPermDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#F59E0B"))
        }
        selectStorageSubTab(storageSubTabIndex)
        selectCustomizeSubTab(customizeSubTabIndex)
        selectMoreSubTab(moreSubTabIndex)
        refreshAllSegmentedPills()
        renderBtDeviceRules()
        updateEqSummaryUi()
        refreshDrillDownScents()
    }

    private fun selectStorageSubTab(subIndex: Int) {
        val clamped = subIndex.coerceIn(0, 2)
        if (clamped == 2 && appLockManager?.duressSessionActive != true && appLockManager?.isModuleLocked(AppLockManager.MOD_ZARCHIVER) == true) {
            guardModuleAccess(AppLockManager.MOD_ZARCHIVER) {
                selectStorageSubTab(2)
            }
            return
        }
        storageSubTabIndex = clamped
        prefs.edit().putInt(KEY_STORAGE_SUB_TAB, storageSubTabIndex).apply()
        scrollStorageModels.visibility = if (storageSubTabIndex == 0) View.VISIBLE else View.GONE
        scrollStorageSystemTools.visibility = if (storageSubTabIndex == 1) View.VISIBLE else View.GONE
        scrollStorageZArchiver.visibility = if (storageSubTabIndex == 2) View.VISIBLE else View.GONE
        val dark = isDarkModeActive()
        val tabs = listOf(btnStorageModels, btnStorageSystemTools, btnStorageZArchiver)
        tabs.forEachIndexed { idx, btn ->
            val selected = idx == storageSubTabIndex
            btn.background = if (selected) {
                makePillDrawable(
                    fillHex = "#2563EB",
                    strokeHex = "#3B82F6",
                    radiusDp = 10f
                )
            } else {
                ColorDrawable(Color.TRANSPARENT)
            }
            btn.setTextColor(
                if (selected) Color.WHITE
                else Color.parseColor(if (dark) "#94A3B8" else "#64748B")
            )
        }
        if (storageSubTabIndex == 0) {
            storageHubController?.render()
            if (storageHubController?.getActiveTab() == StorageHubSubTab.OVERVIEW) {
                appStorageManagerController?.refresh()
            }
        } else if (storageSubTabIndex == 1) {
            systemToolsController?.refresh()
        } else if (storageSubTabIndex == 2) {
            zArchiverController?.refresh()
        }
    }

    private fun selectCustomizeSubTab(subIndex: Int) {
        customizeSubTabIndex = subIndex.coerceIn(0, 2)
        customizeSubHandle.visibility = if (customizeSubTabIndex == 0) View.VISIBLE else View.GONE
        customizeSubOrbs.visibility = if (customizeSubTabIndex == 1) View.VISIBLE else View.GONE
        customizeSubPanel.visibility = if (customizeSubTabIndex == 2) View.VISIBLE else View.GONE
        val dark = isDarkModeActive()
        val tabs = listOf(btnCustomizeHandle, btnCustomizeOrbs, btnCustomizePanel)
        tabs.forEachIndexed { idx, btn ->
            val selected = idx == customizeSubTabIndex
            btn.background = if (selected) {
                makePillDrawable(
                    fillHex = "#2563EB",
                    strokeHex = "#3B82F6",
                    radiusDp = 10f
                )
            } else {
                ColorDrawable(Color.TRANSPARENT)
            }
            btn.setTextColor(
                if (selected) Color.WHITE
                else Color.parseColor(if (dark) "#94A3B8" else "#64748B")
            )
        }
        customizeTabController?.setOrbsPreviewVisible(currentSlideIndex == 3 && customizeSubTabIndex == 1)
    }

    private fun selectMoreSubTab(subIndex: Int) {
        moreSubTabIndex = subIndex.coerceIn(0, 1)
        slideSettings.visibility = if (moreSubTabIndex == 0) View.VISIBLE else View.GONE
        slidePermissions.visibility = if (moreSubTabIndex == 1) View.VISIBLE else View.GONE
        val dark = isDarkModeActive()
        val settingsSelected = moreSubTabIndex == 0
        btnMoreSettings.background = if (settingsSelected) {
            makePillDrawable("#2563EB", "#3B82F6", radiusDp = 10f)
        } else {
            ColorDrawable(Color.TRANSPARENT)
        }
        btnMoreSettings.setTextColor(
            if (settingsSelected) Color.WHITE
            else Color.parseColor(if (dark) "#94A3B8" else "#64748B")
        )
        btnMorePermissions.background = if (!settingsSelected) {
            makePillDrawable("#2563EB", "#3B82F6", radiusDp = 10f)
        } else {
            ColorDrawable(Color.TRANSPARENT)
        }
        btnMorePermissions.setTextColor(
            if (!settingsSelected) Color.WHITE
            else Color.parseColor(if (dark) "#94A3B8" else "#64748B")
        )
    }

    private fun openMorePermissions() {
        selectSlide(4)
        selectMoreSubTab(1)
    }

    private fun selectSlide(index: Int, animate: Boolean = true, direction: Int = 0) {
        val targetIndex = (if (index == 5) 2 else index).coerceIn(0, 4)
        if (targetIndex == 1 && appLockManager?.duressSessionActive != true && appLockManager?.isModuleLocked(AppLockManager.MOD_AI_CHAT) == true) {
            guardModuleAccess(AppLockManager.MOD_AI_CHAT) {
                selectSlide(1, animate = animate, direction = direction)
            }
            return
        }
        val prevIndex = currentSlideIndex
        currentSlideIndex = targetIndex
        ensureTabInitialized(currentSlideIndex)

        val slides: List<View> = listOf(slideHome, slideChat, slideModels, slideCustomize, slideMore)
        slides.forEachIndexed { idx, view ->
            if (idx == currentSlideIndex) {
                view.visibility = View.VISIBLE
                view.translationX = 0f
                if (animate && idx != prevIndex) {
                    val shiftDir = if (direction != 0) direction else if (currentSlideIndex > prevIndex) 1 else -1
                    view.translationX = dpF(28f * shiftDir)
                    view.alpha = 0.65f
                    view.animate().translationX(0f).alpha(1f).setDuration(150L).start()
                } else {
                    view.alpha = 1f
                }
            } else {
                view.visibility = View.GONE
            }
        }
        if (currentSlideIndex == 0) {
            homeDashboardController?.refresh()
        } else if (currentSlideIndex == 2) {
            selectStorageSubTab(storageSubTabIndex)
            systemToolsController?.refresh()
            zArchiverController?.refresh()
        } else if (currentSlideIndex == 3) {
            selectCustomizeSubTab(customizeSubTabIndex)
            customizeTabController?.refresh()
        } else if (currentSlideIndex == 4) {
            selectMoreSubTab(moreSubTabIndex)
            moreTabController?.refresh()
            androidToolboxController?.refresh()
        }
        homeDashboardController?.setHomeSlimeVisible(currentSlideIndex == 0)
        customizeTabController?.setOrbsPreviewVisible(currentSlideIndex == 3 && customizeSubTabIndex == 1)

        val dark = isDarkModeActive()
        val activeColor = Color.parseColor("#3B82F6")
        val inactiveColor = Color.parseColor(if (dark) "#71717A" else "#64748B")

        val indicators = listOf(tabIndicatorHome, tabIndicatorChat, tabIndicatorModels, tabIndicatorCustomize, tabIndicatorMore)
        val icons = listOf(ivTabHome, ivTabChat, ivTabModels, ivTabCustomize, ivTabMore)
        val labels = listOf(tvTabHome, tvTabChat, tvTabModels, tvTabCustomize, tvTabMore)

        for (i in 0..4) {
            val selected = i == currentSlideIndex
            indicators[i].setBackgroundColor(if (selected) activeColor else Color.TRANSPARENT)
            val tint = if (selected) activeColor else inactiveColor
            icons[i].setColorFilter(tint)
            labels[i].setTextColor(tint)
            labels[i].setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        }
        applyDuressDecoyUiState()
    }

    private fun updateAudioDeviceModeUi(mode: String) {
        val pairs = listOf(
            btnDeviceOff to FloatingVolumeService.DEVICE_MODE_OFF,
            btnDeviceAuto to FloatingVolumeService.DEVICE_MODE_AUTO,
            btnDeviceToast to FloatingVolumeService.DEVICE_MODE_TOAST
        )
        pairs.forEach { (btn, key) ->
            styleSegmentedPill(btn, mode == key, "#2563EB", "#3B82F6", 10f)
        }
        layoutDevicePresets.visibility =
            if (mode == FloatingVolumeService.DEVICE_MODE_OFF) View.GONE else View.VISIBLE
    }

    private fun isExternalAudioConnectedLocal(): Boolean {
        val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return devices.any { dev ->
            when (dev.type) {
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_USB_HEADSET -> true
                else -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && (
                    dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    dev.type == AudioDeviceInfo.TYPE_BLE_SPEAKER
                )
            }
        }
    }

    private fun isBluetoothAudioConnectedLocal(): Boolean {
        val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return devices.any { dev ->
            dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && (
                    dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                        dev.type == AudioDeviceInfo.TYPE_BLE_SPEAKER
                    ))
        }
    }

    private fun parseMinutesLocal(hhMm: String, fallback: Int): Int {
        val parts = hhMm.split(":")
        val h = parts.getOrNull(0)?.toIntOrNull() ?: return fallback
        val m = parts.getOrNull(1)?.toIntOrNull() ?: return fallback
        return (h.coerceIn(0, 23) * 60) + m.coerceIn(0, 59)
    }

    private fun isQuietHoursActiveLocal(): Boolean {
        if (!prefs.getBoolean(FloatingVolumeService.KEY_QUIET_HOURS_ENABLED, false)) return false
        val cal = java.util.Calendar.getInstance()
        val nowMin = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)
        val startMin = parseMinutesLocal(
            prefs.getString(FloatingVolumeService.KEY_QUIET_START, "22:30") ?: "22:30",
            22 * 60 + 30
        )
        val endMin = parseMinutesLocal(
            prefs.getString(FloatingVolumeService.KEY_QUIET_END, "07:00") ?: "07:00",
            7 * 60
        )
        return if (startMin <= endMin) {
            nowMin in startMin until endMin
        } else {
            nowMin >= startMin || nowMin < endMin
        }
    }

    private fun updatePresetPriorityStatusRow() {
        val quietActive = isQuietHoursActiveLocal()
        val perAppEnabled = prefs.getBoolean(FloatingVolumeService.KEY_PER_APP_RULES_ENABLED, false)
        val activeAppLabel = if (perAppEnabled) {
            prefs.getString(FloatingVolumeService.KEY_ACTIVE_APP_RULE_LABEL, "") ?: ""
        } else ""
        val btRulesEnabled = prefs.getBoolean(
            FloatingVolumeService.KEY_BT_DEVICE_RULES_ENABLED,
            true
        )
        val activeBtName = if (btRulesEnabled) {
            prefs.getString(FloatingVolumeService.KEY_ACTIVE_BT_RULE_NAME, "") ?: ""
        } else ""
        val deviceMode = prefs.getString(
            FloatingVolumeService.KEY_AUDIO_DEVICE_MODE,
            FloatingVolumeService.DEFAULT_AUDIO_DEVICE_MODE
        ) ?: FloatingVolumeService.DEVICE_MODE_OFF
        val headphonesActive = deviceMode != FloatingVolumeService.DEVICE_MODE_OFF && isExternalAudioConnectedLocal()

        val protectedHidden = prefs.getBoolean(FloatingVolumeService.KEY_IS_PROTECTED_APP_HIDDEN, false)
        val ruleText = when {
            protectedHidden -> "Auto-Hidden (Play Store / System)"
            quietActive -> "Quiet Hours (Top Priority)"
            activeAppLabel.isNotEmpty() -> "App Rule: $activeAppLabel (Wins over BT)"
            activeBtName.isNotEmpty() -> "BT Profile: $activeBtName (Wins over Speaker)"
            headphonesActive -> "Headphones Rule (Active)"
            else -> "Speaker / Manual · Tap for Rule Order"
        }
        tvActiveRuleStatus.text = ruleText

        val dark = isDarkModeActive()
        val manualOverride = prefs.getBoolean(FloatingVolumeService.KEY_MANUAL_OVERRIDE, false)
        val activeId = prefs.getString(KEY_ACTIVE_PRESET_ID, "") ?: ""
        when {
            manualOverride -> {
                tvPresetSyncBadge.text = "Manual ›"
                tvPresetSyncBadge.setTextColor(Color.parseColor(if (dark) "#F59E0B" else "#D97706"))
            }
            activeId == "custom" || activeId.isEmpty() -> {
                tvPresetSyncBadge.text = "Rules ›"
                tvPresetSyncBadge.setTextColor(Color.parseColor(if (dark) "#60A5FA" else "#2563EB"))
            }
            else -> {
                tvPresetSyncBadge.text = "Synced ›"
                tvPresetSyncBadge.setTextColor(Color.parseColor(if (dark) "#34D399" else "#059669"))
            }
        }
    }

    private fun openRulePrecedenceSheet() {
        val quietActive = isQuietHoursActiveLocal()
        val perAppEnabled = prefs.getBoolean(FloatingVolumeService.KEY_PER_APP_RULES_ENABLED, false)
        val activeAppLabel = if (perAppEnabled) {
            prefs.getString(FloatingVolumeService.KEY_ACTIVE_APP_RULE_LABEL, "") ?: ""
        } else ""
        val btRulesEnabled = prefs.getBoolean(
            FloatingVolumeService.KEY_BT_DEVICE_RULES_ENABLED,
            true
        )
        val activeBtName = if (btRulesEnabled) {
            prefs.getString(FloatingVolumeService.KEY_ACTIVE_BT_RULE_NAME, "") ?: ""
        } else ""
        val deviceMode = prefs.getString(
            FloatingVolumeService.KEY_AUDIO_DEVICE_MODE,
            FloatingVolumeService.DEFAULT_AUDIO_DEVICE_MODE
        ) ?: FloatingVolumeService.DEVICE_MODE_OFF
        val headphonesActive = deviceMode != FloatingVolumeService.DEVICE_MODE_OFF && isExternalAudioConnectedLocal()
        val manualOverride = prefs.getBoolean(FloatingVolumeService.KEY_MANUAL_OVERRIDE, false)
        val protectedHidden = prefs.getBoolean(FloatingVolumeService.KEY_IS_PROTECTED_APP_HIDDEN, false)

        val undoTs = prefs.getLong(FloatingVolumeService.KEY_LAST_UNDO_TS_MS, 0L)
        val undoVol = prefs.getInt(FloatingVolumeService.KEY_LAST_UNDO_VOL, -1)
        val undoPct = prefs.getInt(FloatingVolumeService.KEY_LAST_UNDO_PCT, -1)
        val undoReason = prefs.getString(FloatingVolumeService.KEY_LAST_UNDO_REASON, "") ?: ""
        val canUndo = undoVol >= 0 && (System.currentTimeMillis() - undoTs) in 0L..300_000L
        val undoLabel = if (canUndo) {
            val suffix = if (undoReason.isNotBlank()) " ($undoReason)" else ""
            "Undo Volume to ${undoPct.coerceIn(0, 100)}%$suffix"
        } else ""

        guidedSetupController?.showRulePrecedenceSheet(
            quietActive = quietActive,
            activeAppLabel = activeAppLabel,
            activeBtName = activeBtName,
            headphonesActive = headphonesActive,
            manualOverride = manualOverride,
            protectedHidden = protectedHidden,
            canUndoVolume = canUndo,
            undoLabel = undoLabel,
            onUndoVolume = { triggerQuickUndoVolume() }
        )
    }

    private fun triggerQuickUndoVolume() {
        val undoStream = prefs.getInt(FloatingVolumeService.KEY_LAST_UNDO_STREAM, -1)
        val undoVol = prefs.getInt(FloatingVolumeService.KEY_LAST_UNDO_VOL, -1)
        val undoPct = prefs.getInt(FloatingVolumeService.KEY_LAST_UNDO_PCT, -1)
        if (undoStream < 0 || undoVol < 0) {
            Toast.makeText(this, "No recent volume change to undo", Toast.LENGTH_SHORT).show()
            return
        }
        if (FloatingVolumeService.isInstanceRunning) {
            try {
                ContextCompat.startForegroundService(
                    this,
                    Intent(this, FloatingVolumeService::class.java).apply {
                        action = FloatingVolumeService.ACTION_UNDO_VOLUME
                    }
                )
            } catch (_: Exception) {
                runCatching { audioManager.setStreamVolume(undoStream, undoVol, AudioManager.FLAG_SHOW_UI) }
            }
        } else {
            runCatching { audioManager.setStreamVolume(undoStream, undoVol, AudioManager.FLAG_SHOW_UI) }
            prefs.edit().remove(FloatingVolumeService.KEY_LAST_UNDO_VOL).remove(FloatingVolumeService.KEY_LAST_UNDO_TS_MS).apply()
            Toast.makeText(this, "Volume restored to ${undoPct.coerceIn(0, 100)}%", Toast.LENGTH_SHORT).show()
        }
        homeDashboardController?.refresh()
    }

    private fun updateAudioRouteBadge() {
        val hasExternal = isExternalAudioConnectedLocal()
        tvCurrentAudioRoute.text = if (hasExternal) "Headphones" else "Speaker"
        tvCurrentAudioRoute.setTextColor(
            Color.parseColor(if (hasExternal) "#38BDF8" else if (isDarkModeActive()) "#94A3B8" else "#64748B")
        )
    }

    private fun updateServiceButtonsUi() {
        val running = FloatingVolumeService.isInstanceRunning
        if (prefs.getBoolean(FloatingVolumeService.KEY_IS_SERVICE_RUNNING, false) != running) {
            prefs.edit().putBoolean(FloatingVolumeService.KEY_IS_SERVICE_RUNNING, running).apply()
        }
        val stoppedUnexpectedly = FloatingVolumeService.isStoppedUnexpectedly(this, prefs)
        val dark = isDarkModeActive()
        if (running) {
            btnStartService.text = "Floating Service Active"
            btnStartService.background = makePillDrawable(
                fillHex = if (dark) "#064E3B" else "#ECFDF5",
                strokeHex = "#10B981",
                radiusDp = 10f
            )
            btnStartService.setTextColor(Color.parseColor(if (dark) "#6EE7B7" else "#047857"))
            btnStopService.visibility = View.VISIBLE
            btnStopService.background = makePillDrawable(
                fillHex = if (dark) "#450A0A" else "#FEF2F2",
                strokeHex = "#EF4444",
                radiusDp = 10f
            )
            btnStopService.setTextColor(Color.parseColor(if (dark) "#FCA5A5" else "#B91C1C"))
        } else if (stoppedUnexpectedly) {
            btnStartService.text = "↻  Restart Floating Service"
            btnStartService.background = makePillDrawable("#D97706", "#F59E0B", radiusDp = 10f)
            btnStartService.setTextColor(Color.WHITE)
            btnStopService.visibility = View.GONE
        } else {
            btnStartService.text = "▶  Start Floating Service"
            btnStartService.background = makePillDrawable("#2563EB", "#3B82F6", radiusDp = 10f)
            btnStartService.setTextColor(Color.WHITE)
            btnStopService.visibility = View.GONE
        }
        updateHeaderServicePill()
    }

    private fun updateHeaderServicePill() {
        if (!::tvHeaderServicePill.isInitialized || !::layoutHeaderServiceHit.isInitialized) return
        val hasOverlay = Settings.canDrawOverlays(this)
        val running = FloatingVolumeService.isInstanceRunning
        val density = resources.displayMetrics.density
        fun statusDotDrawable(color: Int): android.graphics.drawable.GradientDrawable {
            val sizePx = (7f * density + 0.5f).toInt().coerceAtLeast(6)
            return android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(color)
                setSize(sizePx, sizePx)
            }
        }
        tvHeaderServicePill.compoundDrawablePadding = (5f * density + 0.5f).toInt()
        when {
            !hasOverlay -> {
                tvHeaderServicePill.text = "FIX"
                tvHeaderServicePill.setTextColor(FerriteThemeTokens.STATUS_WARNING)
                tvHeaderServicePill.setCompoundDrawablesWithIntrinsicBounds(
                    statusDotDrawable(FerriteThemeTokens.STATUS_WARNING), null, null, null
                )
                tvHeaderServicePill.background = FerriteThemeTokens.glassPillDrawable(
                    density = density,
                    active = true,
                    accent = FerriteThemeTokens.STATUS_WARNING
                )
                layoutHeaderServiceHit.contentDescription = "Overlay permission missing. Tap to fix"
            }
            running -> {
                tvHeaderServicePill.text = "ON"
                tvHeaderServicePill.setTextColor(FerriteThemeTokens.ACCENT_CYAN)
                tvHeaderServicePill.setCompoundDrawablesWithIntrinsicBounds(
                    statusDotDrawable(FerriteThemeTokens.ACCENT_CYAN), null, null, null
                )
                tvHeaderServicePill.background = FerriteThemeTokens.glassPillDrawable(
                    density = density,
                    active = true,
                    accent = FerriteThemeTokens.ACCENT_CYAN
                )
                layoutHeaderServiceHit.contentDescription = "Overlay service active. Tap to stop; long press for quick actions"
            }
            else -> {
                tvHeaderServicePill.text = "OFF"
                tvHeaderServicePill.setTextColor(FerriteThemeTokens.TEXT_TERTIARY)
                tvHeaderServicePill.setCompoundDrawablesWithIntrinsicBounds(
                    statusDotDrawable(FerriteThemeTokens.TEXT_TERTIARY), null, null, null
                )
                tvHeaderServicePill.background = FerriteThemeTokens.glassPillDrawable(
                    density = density,
                    active = false,
                    accent = FerriteThemeTokens.ACCENT_BLUE
                )
                layoutHeaderServiceHit.contentDescription = "Overlay service stopped. Tap to start; long press for quick actions"
            }
        }
    }

    private fun showQuickServiceSheet() {
        val dlg = Dialog(this)
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        val density = resources.displayMetrics.density
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpI(18), dpI(18), dpI(18), dpI(18))
            background = FerriteThemeTokens.glassCardDrawable(
                density = density,
                radiusDp = 20f,
                denseForReading = false,
                purpleBias = false
            )
        }
        val title = TextView(this).apply {
            text = "Overlay Service"
            setTextColor(FerriteThemeTokens.TEXT_PRIMARY)
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, 0, 0, dpI(4))
        }
        val sub = TextView(this).apply {
            text = when {
                !Settings.canDrawOverlays(this@MainActivity) -> "Display over other apps permission is missing."
                FloatingVolumeService.isInstanceRunning -> "Service is running · tap an action below"
                else -> "Service is stopped · tap an action below"
            }
            setTextColor(FerriteThemeTokens.TEXT_SECONDARY)
            textSize = 12f
            setPadding(0, 0, 0, dpI(14))
        }
        root.addView(title)
        root.addView(sub)

        fun addActionRow(label: String, accentColor: Int, onClick: () -> Unit) {
            val btn = TextView(this).apply {
                text = label
                gravity = Gravity.CENTER_VERTICAL
                setTextColor(accentColor)
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dpI(14), dpI(12), dpI(14), dpI(12))
                background = FerriteThemeTokens.glassPillDrawable(density, active = false)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dpI(8) }
                setOnClickListener {
                    dlg.dismiss()
                    onClick()
                }
            }
            root.addView(btn)
        }

        addActionRow("↻  Restart Overlay Service", FerriteThemeTokens.ACCENT_CYAN) {
            restartFloatingService(openTestPanel = false)
        }
        addActionRow("◉  Open Test Panel", FerriteThemeTokens.ACCENT_BLUE) {
            restartFloatingService(openTestPanel = true)
        }
        addActionRow("✦  Guided Setup & Permissions", FerriteThemeTokens.ACCENT_PURPLE) {
            guidedSetupController?.showSetupSheet(isFirstRun = false)
        }

        dlg.setContentView(root)
        dlg.window?.apply {
            setLayout((resources.displayMetrics.widthPixels * 0.88f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
            FerriteThemeTokens.applyModalBlurIfSupported(this@MainActivity, this)
        }
        dlg.show()
    }

    private fun ensureDefaultPositionsExist() {
        val editor = prefs.edit()
        var changed = false
        if (!prefs.contains(FloatingVolumeService.KEY_POS_X_PORTRAIT)) {
            val (maxPX, maxPY) = getMaxBoundsForOrientation(false)
            editor.putInt(FloatingVolumeService.KEY_POS_X_PORTRAIT, maxPX)
            editor.putInt(FloatingVolumeService.KEY_POS_Y_PORTRAIT, (maxPY * 0.38f).toInt())
            changed = true
        }
        if (!prefs.contains(FloatingVolumeService.KEY_POS_X_LANDSCAPE)) {
            val (maxLX, maxLY) = getMaxBoundsForOrientation(true)
            editor.putInt(FloatingVolumeService.KEY_POS_X_LANDSCAPE, 0)
            editor.putInt(FloatingVolumeService.KEY_POS_Y_LANDSCAPE, (maxLY * 0.25f).toInt())
            changed = true
        }
        if (!prefs.contains(FloatingVolumeService.KEY_BRIGHTNESS_POS_X_PORTRAIT)) {
            val (_, maxPY) = getMaxBoundsForOrientation(false)
            editor.putInt(FloatingVolumeService.KEY_BRIGHTNESS_POS_X_PORTRAIT, 0)
            editor.putInt(FloatingVolumeService.KEY_BRIGHTNESS_POS_Y_PORTRAIT, (maxPY * 0.56f).toInt())
            changed = true
        }
        if (!prefs.contains(FloatingVolumeService.KEY_BRIGHTNESS_POS_X_LANDSCAPE)) {
            val (maxLX, maxLY) = getMaxBoundsForOrientation(true)
            editor.putInt(FloatingVolumeService.KEY_BRIGHTNESS_POS_X_LANDSCAPE, maxLX)
            editor.putInt(FloatingVolumeService.KEY_BRIGHTNESS_POS_Y_LANDSCAPE, (maxLY * 0.30f).toInt())
            changed = true
        }
        if (changed) editor.apply()
    }

    private fun buildDefaultPresetsArray(): JSONArray {
        return JSONArray().apply {
            put(buildPresetJson(
                id = "gaming",
                name = "Gaming",
                widthDp = 44,
                heightDp = 96,
                transparencyPct = 55,
                colorHex = "#06B6D4",
                audioStream = "music",
                hapticStrength = "medium",
                gestureDoubleTap = "none",
                gestureTripleTap = "none",
                gestureInwardFlick = "mini_slider",
                gestureLockedLongPress = "none",
                gestureSwipeUpDiagonal = "assistive_menu",
                gestureSwipeDownDiagonal = "back",
                holdToRepeat = true,
                autoDimSec = 5,
                dimOpacityPct = 15,
                volumeStep = 1,
                maxVolumeLimitPct = 100,
                swipeScrub = true,
                singleTapBehavior = "step_volume",
                overlayDisplayMode = "minimal",
                handleIconStyle = "bars",
                smoothFadeAnimation = true,
                hideInFullscreen = false
            ))
            put(buildPresetJson(
                id = "bedtime",
                name = "Bedtime",
                widthDp = 24,
                heightDp = 112,
                transparencyPct = 28,
                colorHex = "#10B981",
                audioStream = "music",
                hapticStrength = "light",
                gestureDoubleTap = "mute",
                gestureTripleTap = "play_pause",
                gestureInwardFlick = "mini_slider",
                gestureLockedLongPress = "toggle_lock",
                gestureSwipeUpDiagonal = "toggle_extra_dim",
                gestureSwipeDownDiagonal = "home",
                holdToRepeat = true,
                autoDimSec = 3,
                dimOpacityPct = 5,
                volumeStep = 1,
                maxVolumeLimitPct = 60,
                swipeScrub = true,
                singleTapBehavior = "step_volume",
                overlayDisplayMode = "percent_badge",
                handleIconStyle = "arrows",
                smoothFadeAnimation = true,
                hideInFullscreen = false
            ))
            put(buildPresetJson(
                id = "stealth",
                name = "Stealth",
                widthDp = 16,
                heightDp = 124,
                transparencyPct = 12,
                colorHex = "#2563EB",
                audioStream = "music",
                hapticStrength = "light",
                gestureDoubleTap = "none",
                gestureTripleTap = "play_pause",
                gestureInwardFlick = "mini_slider",
                gestureLockedLongPress = "none",
                gestureSwipeUpDiagonal = "none",
                gestureSwipeDownDiagonal = "back",
                holdToRepeat = true,
                autoDimSec = 0,
                dimOpacityPct = 0,
                volumeStep = 1,
                maxVolumeLimitPct = 100,
                swipeScrub = true,
                singleTapBehavior = "step_volume",
                overlayDisplayMode = "minimal",
                handleIconStyle = "dot",
                smoothFadeAnimation = false,
                hideInFullscreen = true
            ))
        }
    }

    private fun buildPresetJson(
        id: String,
        name: String,
        widthDp: Int,
        heightDp: Int,
        transparencyPct: Int,
        colorHex: String,
        audioStream: String,
        hapticStrength: String,
        gestureDoubleTap: String,
        gestureTripleTap: String,
        gestureInwardFlick: String,
        gestureLockedLongPress: String,
        gestureSwipeUpDiagonal: String = FloatingVolumeService.ACTION_ID_HOME,
        gestureSwipeDownDiagonal: String = FloatingVolumeService.ACTION_ID_BACK,
        holdToRepeat: Boolean,
        autoDimSec: Int,
        dimOpacityPct: Int,
        volumeStep: Int,
        maxVolumeLimitPct: Int,
        swipeScrub: Boolean,
        singleTapBehavior: String,
        overlayDisplayMode: String,
        handleIconStyle: String,
        smoothFadeAnimation: Boolean,
        hideInFullscreen: Boolean
    ): JSONObject {
        val cleanDisplay = if (overlayDisplayMode == FloatingVolumeService.DISPLAY_PERCENT_BADGE) {
            FloatingVolumeService.DISPLAY_PERCENT_BADGE
        } else {
            FloatingVolumeService.DISPLAY_MINIMAL
        }
        val cleanSingleTap = if (singleTapBehavior == FloatingVolumeService.SINGLE_TAP_OPEN_PANEL) {
            FloatingVolumeService.SINGLE_TAP_OPEN_PANEL
        } else {
            FloatingVolumeService.SINGLE_TAP_STEP
        }
        return JSONObject().apply {
            put("id", id)
            put("name", name)
            put("widthDp", widthDp.coerceIn(MIN_WIDTH_DP, MAX_WIDTH_DP))
            put("heightDp", heightDp.coerceIn(MIN_HEIGHT_DP, MAX_HEIGHT_DP))
            put("transparencyPct", transparencyPct)
            put("colorHex", colorHex)
            put("audioStream", audioStream)
            put("hapticStrength", hapticStrength)
            put("gestureActions", JSONObject().apply {
                put("doubleTap", gestureDoubleTap)
                put("tripleTap", gestureTripleTap)
                put("inwardFlick", gestureInwardFlick)
                put("lockedLongPress", gestureLockedLongPress)
                put("swipeUpDiagonal", gestureSwipeUpDiagonal)
                put("swipeDownDiagonal", gestureSwipeDownDiagonal)
            })
            put("holdToRepeat", holdToRepeat)
            put("autoDimSeconds", autoDimSec)
            put("dimOpacityPct", dimOpacityPct)
            put("volumeStep", volumeStep)
            put("maxVolumeLimitPct", maxVolumeLimitPct)
            put("swipeScrub", swipeScrub)
            put("singleTapBehavior", cleanSingleTap)
            put("overlayDisplayMode", cleanDisplay)
            put("handleIconStyle", handleIconStyle)
            put("smoothFadeAnimation", smoothFadeAnimation)
            put("hideInFullscreen", hideInFullscreen)
        }
    }

    private fun buildDefaultPerAppRulesArray(): JSONArray {
        return JSONArray().apply {
            put(JSONObject().apply {
                put("id", "rule_youtube")
                put("appLabel", "YouTube")
                put("packageName", "com.google.android.youtube")
                put("presetId", "gaming")
                put("enabled", true)
                put("targetVolumePct", -1)
                put("restoreVolumeOnExit", true)
                put("hideOverlay", false)
            })
            put(JSONObject().apply {
                put("id", "rule_spotify")
                put("appLabel", "Spotify")
                put("packageName", "com.spotify.music")
                put("presetId", "bedtime")
                put("enabled", false)
                put("targetVolumePct", -1)
                put("restoreVolumeOnExit", true)
                put("hideOverlay", false)
            })
        }
    }

    private fun buildDefaultBtDeviceRulesArray(): JSONArray {
        return JSONArray().apply {
            put(JSONObject().apply {
                put("id", "bt_earbuds")
                put("deviceName", "Pixel Buds Pro")
                put("deviceAddress", "A4:C1:38:91:0B:2E")
                put("targetVolumePct", 45)
                put("presetId", "bedtime")
                put("eqPresetId", "vocal")
                put("restoreOnDisconnect", true)
                put("enabled", true)
            })
            put(JSONObject().apply {
                put("id", "bt_car")
                put("deviceName", "Car Audio BT")
                put("deviceAddress", "00:1A:7D:DA:71:13")
                put("targetVolumePct", 90)
                put("presetId", "gaming")
                put("eqPresetId", "bass")
                put("restoreOnDisconnect", true)
                put("enabled", false)
            })
        }
    }

    private fun buildDefaultClipboardVaultArray(): JSONArray {
        return JSONArray().apply {
            put(JSONObject().apply {
                put("id", "clip_sample_1")
                put("text", "Summarize key action items from this snippet offline.")
                put("pinned", true)
                put("createdAt", 1733900000000L)
            })
        }
    }

    private fun ensurePresetsExist() {
        val editor = prefs.edit()
        var dirty = false
        if (!prefs.contains(FloatingVolumeService.KEY_PRESETS_JSON)) {
            editor
                .putString(FloatingVolumeService.KEY_PRESETS_JSON, buildDefaultPresetsArray().toString())
                .putString(FloatingVolumeService.KEY_HEADPHONE_PRESET_ID, "bedtime")
                .putString(FloatingVolumeService.KEY_SPEAKER_PRESET_ID, "gaming")
            dirty = true
        } else {
            val existing = getSavedPresetsArray()
            var migrated = false
            for (i in 0 until existing.length()) {
                val obj = existing.optJSONObject(i) ?: continue
                val id = obj.optString("id", "")
                if (id == "stealth" && obj.optInt("transparencyPct", 12) == 0) {
                    obj.put("transparencyPct", 12)
                    migrated = true
                }
                val gesturesObj = obj.optJSONObject("gestureActions")
                if (gesturesObj == null) {
                    val doubleAct = if (obj.optBoolean("doubleTapMute", false)) FloatingVolumeService.ACTION_ID_MUTE else FloatingVolumeService.ACTION_ID_NONE
                    val tripleAct = if (obj.optBoolean("tripleTapPlayPause", false)) FloatingVolumeService.ACTION_ID_PLAY_PAUSE else FloatingVolumeService.ACTION_ID_NONE
                    val lockedAct = if (id == "bedtime") FloatingVolumeService.ACTION_ID_TOGGLE_LOCK else FloatingVolumeService.ACTION_ID_NONE
                    obj.put("gestureActions", JSONObject().apply {
                        put("doubleTap", doubleAct)
                        put("tripleTap", tripleAct)
                        put("inwardFlick", FloatingVolumeService.ACTION_ID_MINI_SLIDER)
                        put("lockedLongPress", lockedAct)
                        put("swipeUpDiagonal", FloatingVolumeService.ACTION_ID_HOME)
                        put("swipeDownDiagonal", FloatingVolumeService.ACTION_ID_BACK)
                    })
                    migrated = true
                } else if (!gesturesObj.has("swipeUpDiagonal") || !gesturesObj.has("swipeDownDiagonal")) {
                    if (!gesturesObj.has("swipeUpDiagonal")) gesturesObj.put("swipeUpDiagonal", FloatingVolumeService.ACTION_ID_HOME)
                    if (!gesturesObj.has("swipeDownDiagonal")) gesturesObj.put("swipeDownDiagonal", FloatingVolumeService.ACTION_ID_BACK)
                    migrated = true
                }
                if (!obj.has("handleIconStyle") || obj.optString("handleIconStyle", "").isEmpty()) {
                    val inferredIcon = when (id) {
                        "gaming" -> FloatingVolumeService.ICON_STYLE_BARS
                        "stealth" -> FloatingVolumeService.ICON_STYLE_DOT
                        else -> FloatingVolumeService.ICON_STYLE_ARROWS
                    }
                    obj.put("handleIconStyle", inferredIcon)
                    migrated = true
                }
                if (!obj.has("singleTapBehavior")) {
                    val legacyOpen = obj.optString("popoutSliderMode", "") == "single_tap" ||
                        obj.optString("overlayDisplayMode", "") == "slider_focus"
                    obj.put(
                        "singleTapBehavior",
                        if (legacyOpen) FloatingVolumeService.SINGLE_TAP_OPEN_PANEL else FloatingVolumeService.SINGLE_TAP_STEP
                    )
                    migrated = true
                }
                if (obj.optString("overlayDisplayMode", "") == "slider_focus") {
                    obj.put("overlayDisplayMode", FloatingVolumeService.DISPLAY_MINIMAL)
                    migrated = true
                }
                val rawW = obj.optInt("widthDp", FloatingVolumeService.DEFAULT_WIDTH_DP)
                val clampedW = rawW.coerceIn(MIN_WIDTH_DP, MAX_WIDTH_DP)
                if (rawW != clampedW) {
                    obj.put("widthDp", clampedW)
                    migrated = true
                }
                val rawH = obj.optInt("heightDp", FloatingVolumeService.DEFAULT_HEIGHT_DP)
                val clampedH = rawH.coerceIn(MIN_HEIGHT_DP, MAX_HEIGHT_DP)
                if (rawH != clampedH) {
                    obj.put("heightDp", clampedH)
                    migrated = true
                }
            }
            if (migrated) {
                editor.putString(FloatingVolumeService.KEY_PRESETS_JSON, existing.toString())
                dirty = true
            }
        }
        if (!prefs.contains(FloatingVolumeService.KEY_PER_APP_RULES_JSON)) {
            editor.putString(FloatingVolumeService.KEY_PER_APP_RULES_JSON, buildDefaultPerAppRulesArray().toString())
            dirty = true
        }
        if (!prefs.contains(FloatingVolumeService.KEY_BT_DEVICE_RULES_JSON)) {
            editor.putString(FloatingVolumeService.KEY_BT_DEVICE_RULES_JSON, buildDefaultBtDeviceRulesArray().toString())
            dirty = true
        }
        if (!prefs.contains(FloatingVolumeService.KEY_CLIPBOARD_VAULT_JSON)) {
            editor.putString(FloatingVolumeService.KEY_CLIPBOARD_VAULT_JSON, buildDefaultClipboardVaultArray().toString())
            dirty = true
        }
        if (!prefs.contains(FloatingVolumeService.KEY_EQ_ENABLED)) {
            editor
                .putBoolean(FloatingVolumeService.KEY_EQ_ENABLED, true)
                .putString(FloatingVolumeService.KEY_EQ_PRESET_ID, "flat")
                .putString(FloatingVolumeService.KEY_EQ_BANDS_CSV, "0,0,0,0,0")
                .putInt(FloatingVolumeService.KEY_EQ_BASS_BOOST_PCT, 20)
            dirty = true
        }
        if (!prefs.contains(FloatingVolumeService.KEY_ASSISTIVE_ACTIONS)) {
            editor.putString(FloatingVolumeService.KEY_ASSISTIVE_ACTIONS, "flashlight,lock_screen,screenshot,back,home,recents,rotate_toggle,mute")
            dirty = true
        }
        if (dirty) editor.apply()
    }

    private fun getSavedBtDeviceRulesArray(): JSONArray {
        val raw = prefs.getString(FloatingVolumeService.KEY_BT_DEVICE_RULES_JSON, null)
        return try {
            if (raw.isNullOrBlank()) buildDefaultBtDeviceRulesArray() else JSONArray(raw)
        } catch (_: Exception) {
            buildDefaultBtDeviceRulesArray()
        }
    }

    private fun saveBtDeviceRulesArray(arr: JSONArray) {
        prefs.edit().putString(FloatingVolumeService.KEY_BT_DEVICE_RULES_JSON, arr.toString()).apply()
        renderBtDeviceRules()
        updatePresetPriorityStatusRow()
    }

    private fun renderBtDeviceRules() {
        if (!::btDeviceRulesContainer.isInitialized) return
        btDeviceRulesContainer.removeAllViews()
        val arr = getSavedBtDeviceRulesArray()
        val dark = isDarkModeActive()
        for (i in 0 until arr.length()) {
            val rule = arr.optJSONObject(i) ?: continue
            val name = rule.optString("deviceName", "Bluetooth Device")
            val addr = rule.optString("deviceAddress", "")
            val volPct = rule.optInt("targetVolumePct", 60).coerceIn(0, 100)
            val presetId = rule.optString("presetId", "gaming")
            val eqId = rule.optString("eqPresetId", "flat")
            val restoreOnDisconnect = rule.optBoolean("restoreOnDisconnect", true)
            val enabled = rule.optBoolean("enabled", true)

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dpI(10), dpI(8), dpI(10), dpI(8))
                background = makePillDrawable(
                    fillHex = if (dark) "#1E293B" else "#FFFFFF",
                    strokeHex = if (dark) "#334155" else "#CBD5E1",
                    radiusDp = 8f
                )
            }
            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                isClickable = true
                isFocusable = true
                setOnClickListener { showBtDeviceRuleDialog(i, rule) }
            }
            val addrPart = if (addr.isNotEmpty()) " · $addr" else ""
            val eqLabel = eqId.replaceFirstChar { it.uppercase() }
            textCol.addView(TextView(this).apply {
                text = "$name → ${findPresetNameById(presetId)} ($volPct%)"
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(if (dark) "#F8FAFC" else "#0F172A"))
            })
            textCol.addView(TextView(this).apply {
                text = "EQ: $eqLabel${if (restoreOnDisconnect) " · Restore" else ""}$addrPart · Tap to edit"
                textSize = 10f
                setTextColor(Color.parseColor(if (dark) "#94A3B8" else "#64748B"))
            })
            row.addView(textCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

            val toggleBtn = Button(this).apply {
                text = if (enabled) "ON" else "OFF"
                textSize = 10f
                isAllCaps = false
                setSingleLine(true)
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setPadding(dpI(8), dpI(4), dpI(8), dpI(4))
                background = makePillDrawable(
                    fillHex = if (enabled) "#2563EB" else (if (dark) "#0F172A" else "#E2E8F0"),
                    strokeHex = if (enabled) "#3B82F6" else "#475569",
                    radiusDp = 6f
                )
                setTextColor(if (enabled || dark) Color.WHITE else Color.parseColor("#334155"))
                setOnClickListener {
                    val cur = getSavedBtDeviceRulesArray()
                    cur.optJSONObject(i)?.put("enabled", !enabled)
                    saveBtDeviceRulesArray(cur)
                }
            }
            val delBtn = Button(this).apply {
                text = "✕"
                textSize = 10f
                isAllCaps = false
                setSingleLine(true)
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setPadding(dpI(8), dpI(4), dpI(8), dpI(4))
                background = makePillDrawable(
                    fillHex = if (dark) "#450A0A" else "#FEF2F2",
                    strokeHex = "#EF4444",
                    radiusDp = 6f
                )
                setTextColor(Color.parseColor(if (dark) "#FCA5A5" else "#B91C1C"))
                setOnClickListener {
                    val cur = getSavedBtDeviceRulesArray()
                    val next = JSONArray()
                    for (j in 0 until cur.length()) {
                        if (j != i) next.put(cur.get(j))
                    }
                    saveBtDeviceRulesArray(next)
                }
            }
            row.addView(toggleBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dpI(6)
            })
            row.addView(delBtn)
            btDeviceRulesContainer.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dpI(6)
            })
        }
    }

    private fun showBtDeviceRuleDialog(editIndex: Int?, existing: JSONObject?) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpI(18), dpI(12), dpI(18), dpI(4))
        }
        val etName = EditText(this).apply {
            hint = "Device Name (e.g. Sony WH-1000XM5)"
            setText(existing?.optString("deviceName", "") ?: "")
        }
        val etAddr = EditText(this).apply {
            hint = "Bluetooth MAC (optional, e.g. AA:BB:CC:11:22:33)"
            setText(existing?.optString("deviceAddress", "") ?: "")
        }
        val etVol = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "Target Volume % (0-100)"
            setText((existing?.optInt("targetVolumePct", 60) ?: 60).coerceIn(0, 100).toString())
        }
        val spPreset = Spinner(this)
        val presetsArr = getSavedPresetsArray()
        val pNames = mutableListOf<String>()
        val pIds = mutableListOf<String>()
        for (i in 0 until presetsArr.length()) {
            val obj = presetsArr.optJSONObject(i) ?: continue
            pIds.add(obj.optString("id", "preset_$i"))
            pNames.add(obj.optString("name", "Preset"))
        }
        spPreset.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, pNames).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        val curPresetId = existing?.optString("presetId", "") ?: ""
        spPreset.setSelection(pIds.indexOf(curPresetId).let { if (it >= 0) it else 0 }, false)

        val eqIds = listOf("flat", "bass", "vocal", "treble")
        val eqLabels = listOf("EQ Curve: Flat (No Override)", "EQ Curve: Bass Boost", "EQ Curve: Vocal", "EQ Curve: Treble")
        val spEq = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_item, eqLabels).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            val curEq = existing?.optString("eqPresetId", "flat") ?: "flat"
            setSelection(eqIds.indexOf(curEq).let { if (it >= 0) it else 0 }, false)
        }
        val cbRestore = CheckBox(this).apply {
            text = "Restore previous volume on disconnect"
            isChecked = existing?.optBoolean("restoreOnDisconnect", true) ?: true
        }

        box.addView(etName)
        box.addView(etAddr)
        box.addView(etVol)
        box.addView(spPreset)
        box.addView(spEq)
        box.addView(cbRestore)

        FerriteDialogCompat.showDialog(
            context = this,
            title = if (editIndex == null) "Add Bluetooth Device Rule" else "Edit Bluetooth Device Rule",
            customView = box,
            positiveText = if (editIndex == null) "Add Rule" else "Save",
            onPositive = {
                val devName = etName.text.toString().trim()
                val devAddr = etAddr.text.toString().trim()
                if (devName.isEmpty() && devAddr.isEmpty()) {
                    Toast.makeText(this, "Enter a Bluetooth device name or MAC address", Toast.LENGTH_SHORT).show()
                    return@showDialog
                }
                val vol = (etVol.text.toString().trim().toIntOrNull() ?: 60).coerceIn(0, 100)
                val presetId = pIds.getOrElse(spPreset.selectedItemPosition) { pIds.firstOrNull() ?: "gaming" }
                val eqId = eqIds.getOrElse(spEq.selectedItemPosition) { "flat" }
                val cur = getSavedBtDeviceRulesArray()
                val obj = JSONObject().apply {
                    put("id", existing?.optString("id", "")?.takeIf { it.isNotEmpty() } ?: "bt_${System.currentTimeMillis()}")
                    put("deviceName", devName.ifEmpty { devAddr })
                    put("deviceAddress", devAddr)
                    put("targetVolumePct", vol)
                    put("presetId", presetId)
                    put("eqPresetId", eqId)
                    put("restoreOnDisconnect", cbRestore.isChecked)
                    put("enabled", existing?.optBoolean("enabled", true) ?: true)
                }
                if (editIndex != null && editIndex in 0 until cur.length()) {
                    cur.put(editIndex, obj)
                } else {
                    cur.put(obj)
                }
                saveBtDeviceRulesArray(cur)
            },
            negativeText = "Cancel",
            isDark = isDarkModeActive()
        )
    }

    private fun updatePanelSkinSelectorUi() {
        if (!::btnSkinAndroid14.isInitialized) return
        val activeSkin = prefs.getString(
            FloatingVolumeService.KEY_VOLUME_PANEL_SKIN,
            FloatingVolumeService.DEFAULT_VOLUME_PANEL_SKIN
        ) ?: FloatingVolumeService.SKIN_ANDROID14
        val pairs = listOf(
            btnSkinAndroid14 to FloatingVolumeService.SKIN_ANDROID14,
            btnSkinIos to FloatingVolumeService.SKIN_IOS,
            btnSkinMiui to FloatingVolumeService.SKIN_MIUI,
            btnSkinOneUi to FloatingVolumeService.SKIN_ONEUI,
            btnSkinWave to FloatingVolumeService.SKIN_WAVE,
            btnSkinLiquidGlass to FloatingVolumeService.SKIN_LIQUID_GLASS,
            btnSkinNothingDot to FloatingVolumeService.SKIN_NOTHING_DOT
        )
        pairs.forEach { (btn, skinId) ->
            styleSegmentedPill(btn, activeSkin == skinId, "#2563EB", "#3B82F6", 8f)
        }
    }

    private fun updateEqSummaryUi() {
        if (!::tvEqPresetSummary.isInitialized) return
        val enabled = prefs.getBoolean(FloatingVolumeService.KEY_EQ_ENABLED, true)
        val eqPreset = (prefs.getString(FloatingVolumeService.KEY_EQ_PRESET_ID, "flat") ?: "flat")
            .replaceFirstChar { it.uppercase() }
        val bass = prefs.getInt(FloatingVolumeService.KEY_EQ_BASS_BOOST_PCT, 20).coerceIn(0, 100)
        tvEqPresetSummary.text = if (enabled) {
            "Curve: $eqPreset · Bass Boost $bass% (Lazy hardware active in Tool Hub EQ)"
        } else {
            "Equalizer OFF (Zero background audio DSP overhead)"
        }
    }

    private fun getAssistiveActionsList(): List<String> {
        val raw = prefs.getString(FloatingVolumeService.KEY_ASSISTIVE_ACTIONS, "flashlight,lock_screen,screenshot,back,home,recents,rotate_toggle,mute")
            ?: "flashlight,lock_screen,screenshot,back,home,recents,rotate_toggle,mute"
        return raw.split(",").map { it.trim() }.filter { it in assistiveCatalogIds }
    }

    private fun updateAssistiveSummaryUi() {
        val active = getAssistiveActionsList()
        val labels = active.mapNotNull { id ->
            val idx = assistiveCatalogIds.indexOf(id)
            if (idx >= 0) assistiveCatalogLabels[idx] else null
        }
        tvAssistiveSummary.text = if (labels.isEmpty()) {
            "Active Tiles: None selected"
        } else {
            "Active Tiles (${labels.size}): ${labels.joinToString(", ")}"
        }
    }

    private fun showConfigureAssistiveActionsDialog() {
        val activeSet = getAssistiveActionsList().toMutableSet()
        val checked = BooleanArray(assistiveCatalogIds.size) { idx -> assistiveCatalogIds[idx] in activeSet }
        FerriteDialogCompat.showMultiChoiceDialog(
            context = this,
            title = "Assistive Touch Menu Tiles",
            options = assistiveCatalogLabels.toTypedArray<CharSequence>(),
            initialChecked = checked,
            positiveText = "Save",
            negativeText = "Cancel",
            isDark = isDarkModeActive()
        ) { nextChecked ->
            val chosen = mutableListOf<String>()
            for (i in assistiveCatalogIds.indices) {
                if (nextChecked.getOrElse(i) { false }) chosen.add(assistiveCatalogIds[i])
            }
            if (chosen.isEmpty()) {
                chosen.add("flashlight")
            }
            prefs.edit().putString(FloatingVolumeService.KEY_ASSISTIVE_ACTIONS, chosen.joinToString(",")).apply()
            updateAssistiveSummaryUi()
        }
    }

    private fun getSavedPresetsArray(): JSONArray {
        val raw = prefs.getString(FloatingVolumeService.KEY_PRESETS_JSON, null)
        return try {
            if (raw.isNullOrBlank()) buildDefaultPresetsArray() else JSONArray(raw)
        } catch (_: Exception) {
            buildDefaultPresetsArray()
        }
    }

    private fun savePresetsArray(arr: JSONArray) {
        prefs.edit().putString(FloatingVolumeService.KEY_PRESETS_JSON, arr.toString()).apply()
        renderPresetButtons()
        refreshDevicePresetSpinners()
        renderPerAppRules()
    }

    private fun cleanupDeletedPresetReferences(removedId: String, fallbackId: String) {
        if (removedId.isEmpty() || fallbackId.isEmpty()) return
        val editor = prefs.edit()
        var dirty = false
        if (prefs.getString(FloatingVolumeService.KEY_HEADPHONE_PRESET_ID, "") == removedId) {
            editor.putString(FloatingVolumeService.KEY_HEADPHONE_PRESET_ID, fallbackId)
            dirty = true
        }
        if (prefs.getString(FloatingVolumeService.KEY_SPEAKER_PRESET_ID, "") == removedId) {
            editor.putString(FloatingVolumeService.KEY_SPEAKER_PRESET_ID, fallbackId)
            dirty = true
        }
        if (prefs.getString(FloatingVolumeService.KEY_QUIET_PRESET_ID, "") == removedId) {
            editor.putString(FloatingVolumeService.KEY_QUIET_PRESET_ID, fallbackId)
            dirty = true
        }
        val rulesArr = getSavedPerAppRulesArray()
        var rulesChanged = false
        for (i in 0 until rulesArr.length()) {
            val r = rulesArr.optJSONObject(i) ?: continue
            if (r.optString("presetId") == removedId) {
                r.put("presetId", fallbackId)
                rulesChanged = true
            }
        }
        if (rulesChanged) {
            editor.putString(FloatingVolumeService.KEY_PER_APP_RULES_JSON, rulesArr.toString())
            dirty = true
        }
        val btArr = getSavedBtDeviceRulesArray()
        var btChanged = false
        for (i in 0 until btArr.length()) {
            val b = btArr.optJSONObject(i) ?: continue
            if (b.optString("presetId") == removedId) {
                b.put("presetId", fallbackId)
                btChanged = true
            }
        }
        if (btChanged) {
            editor.putString(FloatingVolumeService.KEY_BT_DEVICE_RULES_JSON, btArr.toString())
            dirty = true
        }
        if (dirty) editor.apply()
    }

    private fun getSavedPerAppRulesArray(): JSONArray {
        val raw = prefs.getString(FloatingVolumeService.KEY_PER_APP_RULES_JSON, null)
        return try {
            if (raw.isNullOrBlank()) buildDefaultPerAppRulesArray() else JSONArray(raw)
        } catch (_: Exception) {
            buildDefaultPerAppRulesArray()
        }
    }

    private fun savePerAppRulesArray(arr: JSONArray) {
        prefs.edit().putString(FloatingVolumeService.KEY_PER_APP_RULES_JSON, arr.toString()).apply()
        renderPerAppRules()
    }

    private fun findPresetNameById(presetId: String): String {
        val arr = getSavedPresetsArray()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            if (obj.optString("id") == presetId) return obj.optString("name", presetId)
        }
        return presetId
    }

    private fun renderPerAppRules() {
        perAppRulesContainer.removeAllViews()
        val arr = getSavedPerAppRulesArray()
        val dark = isDarkModeActive()
        for (i in 0 until arr.length()) {
            val rule = arr.optJSONObject(i) ?: continue
            val label = rule.optString("appLabel", "App")
            val pkgName = rule.optString("packageName", "")
            val presetId = rule.optString("presetId", "")
            val enabled = rule.optBoolean("enabled", true)
            val targetVolPct = rule.optInt("targetVolumePct", -1)
            val restoreOnExit = rule.optBoolean("restoreVolumeOnExit", true)
            val hideOverlay = rule.optBoolean("hideOverlay", false)

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dpI(10), dpI(8), dpI(10), dpI(8))
                background = makePillDrawable(
                    fillHex = if (dark) "#1E293B" else "#FFFFFF",
                    strokeHex = if (dark) "#334155" else "#CBD5E1",
                    radiusDp = 8f
                )
            }
            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    showEditPerAppRuleDialog(i, rule)
                }
            }
            val volBadge = if (targetVolPct in 0..100) {
                " · Vol $targetVolPct%${if (restoreOnExit) " ↺" else ""}"
            } else {
                ""
            }
            val hideBadge = if (hideOverlay) " · Hide Overlay" else ""
            val titleTv = TextView(this).apply {
                text = "$label → ${findPresetNameById(presetId)}$volBadge$hideBadge"
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor(if (dark) "#F8FAFC" else "#0F172A"))
            }
            val subTv = TextView(this).apply {
                text = "$pkgName · Tap to edit"
                textSize = 10f
                setTextColor(Color.parseColor(if (dark) "#94A3B8" else "#64748B"))
            }
            textCol.addView(titleTv)
            textCol.addView(subTv)
            row.addView(textCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

            val toggleBtn = Button(this).apply {
                text = if (enabled) "ON" else "OFF"
                textSize = 10f
                isAllCaps = false
                setSingleLine(true)
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setPadding(dpI(8), dpI(4), dpI(8), dpI(4))
                background = makePillDrawable(
                    fillHex = if (enabled) "#2563EB" else (if (dark) "#0F172A" else "#E2E8F0"),
                    strokeHex = if (enabled) "#3B82F6" else "#475569",
                    radiusDp = 6f
                )
                setTextColor(if (enabled || dark) Color.WHITE else Color.parseColor("#334155"))
                setOnClickListener {
                    val updated = getSavedPerAppRulesArray()
                    updated.optJSONObject(i)?.put("enabled", !enabled)
                    savePerAppRulesArray(updated)
                }
            }
            val delBtn = Button(this).apply {
                text = "✕"
                textSize = 10f
                isAllCaps = false
                setSingleLine(true)
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setPadding(dpI(8), dpI(4), dpI(8), dpI(4))
                background = makePillDrawable(
                    fillHex = if (dark) "#450A0A" else "#FEF2F2",
                    strokeHex = "#EF4444",
                    radiusDp = 6f
                )
                setTextColor(Color.parseColor(if (dark) "#FCA5A5" else "#B91C1C"))
                setOnClickListener {
                    val current = getSavedPerAppRulesArray()
                    val next = JSONArray()
                    for (j in 0 until current.length()) {
                        if (j != i) next.put(current.get(j))
                    }
                    savePerAppRulesArray(next)
                }
            }
            row.addView(toggleBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dpI(6)
            })
            row.addView(delBtn)
            perAppRulesContainer.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dpI(6)
            })
        }
    }

    private fun showAddPerAppRuleDialog() {
        showPerAppRuleDialog(editIndex = null, existing = null)
    }

    private fun showEditPerAppRuleDialog(index: Int, existing: JSONObject) {
        showPerAppRuleDialog(editIndex = index, existing = existing)
    }

    private fun showPerAppRuleDialog(editIndex: Int?, existing: JSONObject?) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpI(18), dpI(12), dpI(18), dpI(4))
        }
        val etLabel = EditText(this).apply {
            hint = "App label (e.g. VLC Player)"
            setText(existing?.optString("appLabel", "") ?: "")
        }
        val etPkg = EditText(this).apply {
            hint = "Package ID (e.g. org.videolan.vlc)"
            setText(existing?.optString("packageName", "") ?: "")
        }
        val spPreset = Spinner(this)
        val arr = getSavedPresetsArray()
        val names = mutableListOf<String>()
        val ids = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            ids.add(obj.optString("id", "preset_$i"))
            names.add(obj.optString("name", "Preset"))
        }
        spPreset.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, names).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        val existingPresetId = existing?.optString("presetId", "") ?: ""
        val selectedPresetIdx = ids.indexOf(existingPresetId).let { if (it >= 0) it else 0 }
        spPreset.setSelection(selectedPresetIdx, false)

        val existingVol = existing?.optInt("targetVolumePct", -1) ?: -1
        val etTargetVol = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "Target volume % (optional, 0-100)"
            if (existingVol in 0..100) {
                setText(existingVol.toString())
            }
        }
        val cbRestoreOnExit = CheckBox(this).apply {
            text = "Restore previous volume on app exit"
            isChecked = existing?.optBoolean("restoreVolumeOnExit", true) ?: true
        }
        val cbHideOverlay = CheckBox(this).apply {
            text = "Hide floating overlay while app is open"
            isChecked = existing?.optBoolean("hideOverlay", false) ?: false
        }

        box.addView(etLabel)
        box.addView(etPkg)
        box.addView(spPreset)
        box.addView(etTargetVol)
        box.addView(cbRestoreOnExit)
        box.addView(cbHideOverlay)

        FerriteDialogCompat.showDialog(
            context = this,
            title = if (editIndex == null) "Add Per-App Preset Rule" else "Edit Per-App Rule",
            customView = box,
            positiveText = if (editIndex == null) "Add Rule" else "Save Rule",
            onPositive = {
                val pkgName = etPkg.text.toString().trim()
                if (pkgName.isEmpty()) {
                    Toast.makeText(this, "Enter an Android package name", Toast.LENGTH_SHORT).show()
                    return@showDialog
                }
                val label = etLabel.text.toString().trim().ifEmpty { pkgName.substringAfterLast('.') }
                val presetId = ids.getOrElse(spPreset.selectedItemPosition) { ids.firstOrNull() ?: "gaming" }
                val rawVol = etTargetVol.text.toString().trim()
                val parsedVol = if (rawVol.isEmpty()) -1 else (rawVol.toIntOrNull()?.coerceIn(0, 100) ?: -1)
                val current = getSavedPerAppRulesArray()
                val ruleJson = JSONObject().apply {
                    put("id", existing?.optString("id", "")?.takeIf { it.isNotEmpty() } ?: "rule_${System.currentTimeMillis()}")
                    put("appLabel", label)
                    put("packageName", pkgName)
                    put("presetId", presetId)
                    put("enabled", existing?.optBoolean("enabled", true) ?: true)
                    put("targetVolumePct", parsedVol)
                    put("restoreVolumeOnExit", cbRestoreOnExit.isChecked)
                    put("hideOverlay", cbHideOverlay.isChecked)
                }
                if (editIndex != null && editIndex in 0 until current.length()) {
                    current.put(editIndex, ruleJson)
                } else {
                    current.put(ruleJson)
                }
                savePerAppRulesArray(current)
            },
            negativeText = "Cancel",
            isDark = isDarkModeActive()
        )
    }

    private fun renderPresetButtons() {
        presetContainer.removeAllViews()
        val arr = getSavedPresetsArray()
        val activeId = prefs.getString(KEY_ACTIVE_PRESET_ID, "")
        val dark = isDarkModeActive()
        val marginPx = dpI(8)
        val hPad = dpI(14)
        val vPad = dpI(8)

        for (i in 0 until arr.length()) {
            val presetObj = arr.optJSONObject(i) ?: continue
            val id = presetObj.optString("id", "preset_$i")
            val name = presetObj.optString("name", "Preset")
            val selected = id == activeId

            val btn = Button(this).apply {
                text = name
                textSize = 12f
                isAllCaps = false
                setSingleLine(true)
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setPadding(hPad, vPad, hPad, vPad)
                background = makePillDrawable(
                    fillHex = if (selected) (if (dark) "#172554" else "#EFF6FF") else (if (dark) "#1E293B" else "#FFFFFF"),
                    strokeHex = if (selected) "#3B82F6" else (if (dark) "#334155" else "#CBD5E1"),
                    strokeWidthDp = if (selected) 2 else 1,
                    radiusDp = 10f
                )
                setTextColor(
                    Color.parseColor(
                        if (selected) (if (dark) "#93C5FD" else "#1D4ED8")
                        else (if (dark) "#E2E8F0" else "#334155")
                    )
                )
                setOnClickListener {
                    selectedEditPresetId = id
                    applyPresetObject(presetObj)
                }
                setOnLongClickListener {
                    showPresetEditorDialog(i, presetObj)
                    true
                }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = marginPx
            }
            presetContainer.addView(btn, lp)
        }
    }

    private fun resolveEditedPresetEntry(): Pair<Int, JSONObject>? {
        val arr = getSavedPresetsArray()
        if (arr.length() == 0) return null
        val activeId = prefs.getString(KEY_ACTIVE_PRESET_ID, "") ?: ""
        val targetId = selectedEditPresetId?.takeIf { it.isNotEmpty() }
            ?: activeId.takeIf { it.isNotEmpty() && it != "custom" }
        if (targetId != null) {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optString("id") == targetId) {
                    selectedEditPresetId = targetId
                    return i to obj
                }
            }
        }
        val first = arr.optJSONObject(0) ?: return null
        selectedEditPresetId = first.optString("id", "preset_0")
        return 0 to first
    }

    private fun syncInlinePresetEditorViews(preserveFocusedInputs: Boolean = false) {
        val arr = getSavedPresetsArray()
        val entry = resolveEditedPresetEntry() ?: return
        val preset = entry.second
        val name = preset.optString("name", "Preset")
        val singleTap = if (preset.optString("singleTapBehavior", FloatingVolumeService.SINGLE_TAP_STEP) == FloatingVolumeService.SINGLE_TAP_OPEN_PANEL) {
            FloatingVolumeService.SINGLE_TAP_OPEN_PANEL
        } else {
            FloatingVolumeService.SINGLE_TAP_STEP
        }
        val iconStyle = preset.optString("handleIconStyle", FloatingVolumeService.DEFAULT_HANDLE_ICON_STYLE)
        val opacity = preset.optInt("transparencyPct", FloatingVolumeService.DEFAULT_TRANSPARENCY_PCT).coerceIn(0, 100)
        val maxCap = preset.optInt("maxVolumeLimitPct", 100).coerceIn(30, 100)
        val colorHex = preset.optString("colorHex", "#2563EB")
        val parsedColor = try { Color.parseColor(colorHex) } catch (_: Exception) { FloatingVolumeService.DEFAULT_COLOR }

        syncingInlinePresetEditor = true
        tvEditingPresetLabel.text = "Editing: $name"
        btnDeletePresetInline.visibility = if (arr.length() > 1) View.VISIBLE else View.GONE

        if (!(preserveFocusedInputs && etEditPresetName.hasFocus())) {
            if (etEditPresetName.text.toString() != name) {
                etEditPresetName.setText(name)
            }
        }
        val tapIdx = inlineSingleTapIds.indexOf(singleTap).let { if (it >= 0) it else 0 }
        if (spinnerEditPresetSingleTap.selectedItemPosition != tapIdx) {
            spinnerEditPresetSingleTap.setSelection(tapIdx, false)
        }
        val iconIdx = inlineIconIds.indexOf(iconStyle).let { if (it >= 0) it else 0 }
        if (spinnerEditPresetIcon.selectedItemPosition != iconIdx) {
            spinnerEditPresetIcon.setSelection(iconIdx, false)
        }
        if (!(preserveFocusedInputs && etEditPresetOpacity.hasFocus())) {
            val opStr = opacity.toString()
            if (etEditPresetOpacity.text.toString() != opStr) {
                etEditPresetOpacity.setText(opStr)
            }
        }
        if (!(preserveFocusedInputs && etEditPresetMaxCap.hasFocus())) {
            val capStr = maxCap.toString()
            if (etEditPresetMaxCap.text.toString() != capStr) {
                etEditPresetMaxCap.setText(capStr)
            }
        }
        val dark = isDarkModeActive()
        btnEditPresetColor.background = GradientDrawable().apply {
            this.shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(8f)
            setColor(parsedColor)
            setStroke(dpI(1), Color.parseColor(if (dark) "#64748B" else "#94A3B8"))
        }
        btnEditPresetColor.text = ""
        spinnerEditPresetSingleTap.post { syncingInlinePresetEditor = false }
    }

    private fun updateEditedPresetInPlace(
        applyLiveToOverlay: Boolean,
        preserveFocusedInputs: Boolean = true,
        mutator: (JSONObject) -> Unit
    ) {
        val arr = getSavedPresetsArray()
        val entry = resolveEditedPresetEntry() ?: return
        val idx = entry.first
        val obj = arr.optJSONObject(idx) ?: return
        val id = obj.optString("id", "preset_$idx")
        mutator(obj)
        arr.put(idx, obj)

        prefs.edit().putString(FloatingVolumeService.KEY_PRESETS_JSON, arr.toString()).apply()
        renderPresetButtons()
        refreshDevicePresetSpinners()
        renderPerAppRules()
        tvEditingPresetLabel.text = "Editing: ${obj.optString("name", "Preset")}"

        if (applyLiveToOverlay) {
            val colorStr = obj.optString("colorHex", "#2563EB")
            val parsedColor = try { Color.parseColor(colorStr) } catch (_: Exception) { FloatingVolumeService.DEFAULT_COLOR }
            val singleTap = if (obj.optString("singleTapBehavior", FloatingVolumeService.SINGLE_TAP_STEP) == FloatingVolumeService.SINGLE_TAP_OPEN_PANEL) {
                FloatingVolumeService.SINGLE_TAP_OPEN_PANEL
            } else {
                FloatingVolumeService.SINGLE_TAP_STEP
            }
            val iconStyle = obj.optString("handleIconStyle", FloatingVolumeService.DEFAULT_HANDLE_ICON_STYLE)
            val opacity = obj.optInt("transparencyPct", FloatingVolumeService.DEFAULT_TRANSPARENCY_PCT).coerceIn(0, 100)
            val maxCap = obj.optInt("maxVolumeLimitPct", 100).coerceIn(30, 100)
            val nextSeq = prefs.getInt(FloatingVolumeService.KEY_PRESET_APPLY_SEQ, 0) + 1

            suppressPrefReload = true
            prefs.edit()
                .putString(KEY_ACTIVE_PRESET_ID, id)
                .putBoolean(FloatingVolumeService.KEY_MANUAL_OVERRIDE, false)
                .putString(FloatingVolumeService.KEY_SINGLE_TAP_BEHAVIOR, singleTap)
                .putString(FloatingVolumeService.KEY_HANDLE_ICON_STYLE, iconStyle)
                .putInt(FloatingVolumeService.KEY_TRANSPARENCY_PCT, opacity)
                .putInt(FloatingVolumeService.KEY_MAX_VOLUME_LIMIT_PCT, maxCap)
                .putInt(FloatingVolumeService.KEY_OVERLAY_COLOR, parsedColor)
                .putInt(FloatingVolumeService.KEY_PRESET_APPLY_SEQ, nextSeq)
                .apply()
            suppressPrefReload = false

            snapAllOrientationsToEdgeIfNeeded()
            syncLiveEditFieldsToCustomizeAndSettings(singleTap, iconStyle, opacity, maxCap, parsedColor)
            renderPresetButtons()
            updatePresetPriorityStatusRow()
        }
        if (!preserveFocusedInputs) {
            syncInlinePresetEditorViews(preserveFocusedInputs = false)
        }
    }

    private fun syncLiveEditFieldsToCustomizeAndSettings(
        singleTapBehavior: String,
        @Suppress("UNUSED_PARAMETER") iconStyle: String,
        opacity: Int,
        maxCap: Int,
        colorInt: Int
    ) {
        syncingViews = true
        val myGen = ++syncGeneration
        val opensPanel = singleTapBehavior == FloatingVolumeService.SINGLE_TAP_OPEN_PANEL
        switchSingleTapSlider.isChecked = opensPanel
        updateSingleTapButtonsUi()
        updateHandleIconStyleButtonsUi()
        seekBarTransparency.progress = (opacity - MIN_ALPHA_PCT).coerceIn(0, MAX_ALPHA_PCT - MIN_ALPHA_PCT)
        tvTransparencyValue.text = "$opacity%"
        seekBarMaxLimit.progress = (maxCap - 30).coerceIn(0, 70)
        tvMaxLimitValue.text = "$maxCap%"
        applyColorToPickerViews(colorInt)
        spinnerQuietPreset.post {
            if (myGen == syncGeneration) syncingViews = false
        }
    }

    private fun showInlinePresetColorDialog(initialColorInt: Int, onPicked: (String) -> Unit) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpI(20), dpI(14), dpI(20), dpI(8))
        }
        var currentColor = initialColorInt
        val preview = View(this).apply {
            setBackgroundColor(currentColor)
        }
        container.addView(preview, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dpI(34)).apply {
            bottomMargin = dpI(12)
        })

        val swatchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        val swatches = listOf("#2563EB", "#10B981", "#F59E0B", "#E11D48", "#06B6D4", "#F8FAFC")
        lateinit var sbR: SeekBar
        lateinit var sbG: SeekBar
        lateinit var sbB: SeekBar
        var updatingBars = false

        swatches.forEachIndexed { i, hex ->
            val swatchColor = Color.parseColor(hex)
            val btn = View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(swatchColor)
                    setStroke(dpI(2), Color.parseColor("#94A3B8"))
                }
                setOnClickListener {
                    currentColor = swatchColor
                    preview.setBackgroundColor(currentColor)
                    updatingBars = true
                    sbR.progress = Color.red(currentColor)
                    sbG.progress = Color.green(currentColor)
                    sbB.progress = Color.blue(currentColor)
                    updatingBars = false
                }
            }
            swatchRow.addView(btn, LinearLayout.LayoutParams(dpI(32), dpI(32)).apply {
                if (i < swatches.lastIndex) marginEnd = dpI(10)
            })
        }
        container.addView(swatchRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dpI(12)
        })

        fun makeChannelBar(label: String, initial: Int): SeekBar {
            container.addView(TextView(this).apply {
                text = label
                textSize = 11f
            })
            val sb = SeekBar(this).apply {
                max = 255
                progress = initial
            }
            container.addView(sb)
            return sb
        }
        sbR = makeChannelBar("Red", Color.red(currentColor))
        sbG = makeChannelBar("Green", Color.green(currentColor))
        sbB = makeChannelBar("Blue", Color.blue(currentColor))

        val listener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (updatingBars || !fromUser) return
                currentColor = Color.rgb(sbR.progress, sbG.progress, sbB.progress)
                preview.setBackgroundColor(currentColor)
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        }
        sbR.setOnSeekBarChangeListener(listener)
        sbG.setOnSeekBarChangeListener(listener)
        sbB.setOnSeekBarChangeListener(listener)

        FerriteDialogCompat.showDialog(
            context = this,
            title = "Preset Color",
            customView = container,
            positiveText = "Apply",
            onPositive = {
                onPicked(String.format(java.util.Locale.ROOT, "#%06X", 0xFFFFFF and currentColor))
            },
            negativeText = "Cancel",
            isDark = isDarkModeActive()
        )
    }

    private fun setupGestureSpinnerAdapters() {
        val actionAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, gestureActionLabels).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        spinnerGestureDoubleTap.adapter = actionAdapter
        spinnerGestureTripleTap.adapter = actionAdapter
        spinnerGestureInwardFlick.adapter = actionAdapter
        spinnerGestureLockedLongPress.adapter = actionAdapter
        spinnerGestureSwipeUpDiagonal.adapter = actionAdapter
        spinnerGestureSwipeDownDiagonal.adapter = actionAdapter

        val singleTapAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, inlineSingleTapLabels).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        spinnerEditPresetSingleTap.adapter = singleTapAdapter

        val iconAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, inlineIconLabels).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        spinnerEditPresetIcon.adapter = iconAdapter
    }

    private fun refreshDevicePresetSpinners() {
        val arr = getSavedPresetsArray()
        val names = mutableListOf<String>()
        presetIdsCache.clear()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            presetIdsCache.add(obj.optString("id", "preset_$i"))
            names.add(obj.optString("name", "Preset"))
        }
        if (names.isEmpty()) return

        val sig = presetIdsCache.joinToString("|") + "::" + names.joinToString("|")
        if (sig != lastSpinnerPresetSignature) {
            lastSpinnerPresetSignature = sig
            val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, names).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            spinnerHeadphonePreset.adapter = adapter
            spinnerSpeakerPreset.adapter = adapter
            spinnerQuietPreset.adapter = adapter
            spinnerDndPreset.adapter = adapter
        }

        val hpId = prefs.getString(FloatingVolumeService.KEY_HEADPHONE_PRESET_ID, "bedtime")
        val spId = prefs.getString(FloatingVolumeService.KEY_SPEAKER_PRESET_ID, "gaming")
        val qId = prefs.getString(FloatingVolumeService.KEY_QUIET_PRESET_ID, "bedtime")
        val dndId = prefs.getString(FloatingVolumeService.KEY_DND_PRESET_ID, "bedtime")
        val hpIdx = presetIdsCache.indexOf(hpId).let { if (it >= 0) it else 0 }
        val spIdx = presetIdsCache.indexOf(spId).let { if (it >= 0) it else 0 }
        val qIdx = presetIdsCache.indexOf(qId).let { if (it >= 0) it else 0 }
        val dndIdx = presetIdsCache.indexOf(dndId).let { if (it >= 0) it else 0 }
        spinnerHeadphonePreset.setSelection(hpIdx, false)
        spinnerSpeakerPreset.setSelection(spIdx, false)
        spinnerQuietPreset.setSelection(qIdx, false)
        spinnerDndPreset.setSelection(dndIdx, false)
    }

    private fun applyPresetObject(obj: JSONObject) {
        val colorStr = obj.optString("colorHex", "#2563EB")
        val parsedColor = try { Color.parseColor(colorStr) } catch (_: Exception) { FloatingVolumeService.DEFAULT_COLOR }
        val hapticStrength = obj.optString(
            "hapticStrength",
            if (obj.optBoolean("hapticTap", true)) FloatingVolumeService.HAPTIC_MEDIUM else FloatingVolumeService.HAPTIC_OFF
        )
        val gestures = obj.optJSONObject("gestureActions")
        val gDouble = gestures?.optString("doubleTap")?.takeIf { it.isNotEmpty() }
            ?: if (obj.optBoolean("doubleTapMute", false)) FloatingVolumeService.ACTION_ID_MUTE else FloatingVolumeService.ACTION_ID_NONE
        val gTriple = gestures?.optString("tripleTap")?.takeIf { it.isNotEmpty() }
            ?: if (obj.optBoolean("tripleTapPlayPause", false)) FloatingVolumeService.ACTION_ID_PLAY_PAUSE else FloatingVolumeService.ACTION_ID_NONE
        val gFlick = gestures?.optString("inwardFlick")?.takeIf { it.isNotEmpty() }
            ?: FloatingVolumeService.ACTION_ID_MINI_SLIDER
        val gLocked = gestures?.optString("lockedLongPress")?.takeIf { it.isNotEmpty() }
            ?: FloatingVolumeService.ACTION_ID_NONE
        val gSwipeUpDiag = gestures?.optString("swipeUpDiagonal")?.takeIf { it.isNotEmpty() }
            ?: FloatingVolumeService.ACTION_ID_HOME
        val gSwipeDownDiag = gestures?.optString("swipeDownDiagonal")?.takeIf { it.isNotEmpty() }
            ?: FloatingVolumeService.ACTION_ID_BACK
        val rawDisplayMode = obj.optString("overlayDisplayMode", FloatingVolumeService.DISPLAY_MINIMAL)
        val cleanDisplayMode = if (rawDisplayMode == FloatingVolumeService.DISPLAY_PERCENT_BADGE) {
            FloatingVolumeService.DISPLAY_PERCENT_BADGE
        } else {
            FloatingVolumeService.DISPLAY_MINIMAL
        }
        val singleTap = when {
            obj.has("singleTapBehavior") -> {
                if (obj.optString("singleTapBehavior") == FloatingVolumeService.SINGLE_TAP_OPEN_PANEL) {
                    FloatingVolumeService.SINGLE_TAP_OPEN_PANEL
                } else {
                    FloatingVolumeService.SINGLE_TAP_STEP
                }
            }
            obj.optString("popoutSliderMode", "") == "single_tap" || rawDisplayMode == "slider_focus" ->
                FloatingVolumeService.SINGLE_TAP_OPEN_PANEL
            else -> FloatingVolumeService.SINGLE_TAP_STEP
        }
        val nextSeq = prefs.getInt(FloatingVolumeService.KEY_PRESET_APPLY_SEQ, 0) + 1
        val presetId = obj.optString("id", "")
        val deviceMode = prefs.getString(
            FloatingVolumeService.KEY_AUDIO_DEVICE_MODE,
            FloatingVolumeService.DEFAULT_AUDIO_DEVICE_MODE
        ) ?: FloatingVolumeService.DEVICE_MODE_OFF
        val anyRuleActive = isQuietHoursActiveLocal() ||
            (prefs.getBoolean(FloatingVolumeService.KEY_PER_APP_RULES_ENABLED, false) &&
                !prefs.getString(FloatingVolumeService.KEY_ACTIVE_APP_RULE_LABEL, "").isNullOrEmpty()) ||
            (deviceMode == FloatingVolumeService.DEVICE_MODE_AUTO && isExternalAudioConnectedLocal())

        if (presetId.isNotEmpty() && presetId != "custom") {
            selectedEditPresetId = presetId
        }

        suppressPrefReload = true
        prefs.edit()
            .putString(KEY_ACTIVE_PRESET_ID, presetId)
            .putBoolean(FloatingVolumeService.KEY_MANUAL_OVERRIDE, anyRuleActive)
            .putInt(FloatingVolumeService.KEY_PRESET_APPLY_SEQ, nextSeq)
            .putInt(FloatingVolumeService.KEY_WIDTH_DP, obj.optInt("widthDp", FloatingVolumeService.DEFAULT_WIDTH_DP).coerceIn(MIN_WIDTH_DP, MAX_WIDTH_DP))
            .putInt(FloatingVolumeService.KEY_HEIGHT_DP, obj.optInt("heightDp", FloatingVolumeService.DEFAULT_HEIGHT_DP).coerceIn(MIN_HEIGHT_DP, MAX_HEIGHT_DP))
            .putInt(FloatingVolumeService.KEY_TRANSPARENCY_PCT, obj.optInt("transparencyPct", FloatingVolumeService.DEFAULT_TRANSPARENCY_PCT))
            .putInt(FloatingVolumeService.KEY_OVERLAY_COLOR, parsedColor)
            .putString(FloatingVolumeService.KEY_AUDIO_STREAM, obj.optString("audioStream", FloatingVolumeService.STREAM_MUSIC))
            .putString(FloatingVolumeService.KEY_HAPTIC_STRENGTH, hapticStrength)
            .putString(FloatingVolumeService.KEY_GESTURE_DOUBLE_TAP, gDouble)
            .putString(FloatingVolumeService.KEY_GESTURE_TRIPLE_TAP, gTriple)
            .putString(FloatingVolumeService.KEY_GESTURE_INWARD_FLICK, gFlick)
            .putString(FloatingVolumeService.KEY_GESTURE_LOCKED_LONG_PRESS, gLocked)
            .putString(FloatingVolumeService.KEY_GESTURE_SWIPE_UP_DIAGONAL, gSwipeUpDiag)
            .putString(FloatingVolumeService.KEY_GESTURE_SWIPE_DOWN_DIAGONAL, gSwipeDownDiag)
            .putBoolean(FloatingVolumeService.KEY_HOLD_TO_REPEAT, obj.optBoolean("holdToRepeat", true))
            .putInt(FloatingVolumeService.KEY_AUTO_DIM_SEC, obj.optInt("autoDimSeconds", FloatingVolumeService.DEFAULT_AUTO_DIM_SEC))
            .putInt(FloatingVolumeService.KEY_DIM_OPACITY_PCT, obj.optInt("dimOpacityPct", FloatingVolumeService.DEFAULT_DIM_OPACITY_PCT))
            .putInt(FloatingVolumeService.KEY_VOLUME_STEP, obj.optInt("volumeStep", 1))
            .putInt(FloatingVolumeService.KEY_MAX_VOLUME_LIMIT_PCT, obj.optInt("maxVolumeLimitPct", FloatingVolumeService.DEFAULT_MAX_VOLUME_LIMIT_PCT))
            .putBoolean(FloatingVolumeService.KEY_SWIPE_SCRUB, obj.optBoolean("swipeScrub", true))
            .putString(FloatingVolumeService.KEY_SINGLE_TAP_BEHAVIOR, singleTap)
            .putString(FloatingVolumeService.KEY_DISPLAY_MODE, cleanDisplayMode)
            .putString(FloatingVolumeService.KEY_HANDLE_ICON_STYLE, obj.optString("handleIconStyle", FloatingVolumeService.DEFAULT_HANDLE_ICON_STYLE))
            .putBoolean(FloatingVolumeService.KEY_SMOOTH_FADE, obj.optBoolean("smoothFadeAnimation", true))
            .putBoolean(FloatingVolumeService.KEY_HIDE_FULLSCREEN, obj.optBoolean("hideInFullscreen", false))
            .apply()
        suppressPrefReload = false

        snapAllOrientationsToEdgeIfNeeded()
        loadSavedSettingsIntoViews()
        Toast.makeText(this, "Applied ${obj.optString("name", "Preset")}", Toast.LENGTH_SHORT).show()
    }

    private fun captureCurrentSettingsAsPreset(id: String, name: String): JSONObject {
        val colorInt = prefs.getInt(FloatingVolumeService.KEY_OVERLAY_COLOR, FloatingVolumeService.DEFAULT_COLOR)
        val colorHex = String.format(java.util.Locale.ROOT, "#%06X", 0xFFFFFF and colorInt)
        val hapticStrength = prefs.getString(
            FloatingVolumeService.KEY_HAPTIC_STRENGTH,
            FloatingVolumeService.DEFAULT_HAPTIC_STRENGTH
        ) ?: FloatingVolumeService.HAPTIC_MEDIUM
        return buildPresetJson(
            id = id,
            name = name,
            widthDp = prefs.getInt(FloatingVolumeService.KEY_WIDTH_DP, FloatingVolumeService.DEFAULT_WIDTH_DP).coerceIn(MIN_WIDTH_DP, MAX_WIDTH_DP),
            heightDp = prefs.getInt(FloatingVolumeService.KEY_HEIGHT_DP, FloatingVolumeService.DEFAULT_HEIGHT_DP).coerceIn(MIN_HEIGHT_DP, MAX_HEIGHT_DP),
            transparencyPct = prefs.getInt(FloatingVolumeService.KEY_TRANSPARENCY_PCT, FloatingVolumeService.DEFAULT_TRANSPARENCY_PCT),
            colorHex = colorHex,
            audioStream = prefs.getString(FloatingVolumeService.KEY_AUDIO_STREAM, FloatingVolumeService.DEFAULT_STREAM) ?: FloatingVolumeService.STREAM_MUSIC,
            hapticStrength = hapticStrength,
            gestureDoubleTap = prefs.getString(FloatingVolumeService.KEY_GESTURE_DOUBLE_TAP, FloatingVolumeService.DEFAULT_GESTURE_DOUBLE_TAP) ?: FloatingVolumeService.ACTION_ID_NONE,
            gestureTripleTap = prefs.getString(FloatingVolumeService.KEY_GESTURE_TRIPLE_TAP, FloatingVolumeService.DEFAULT_GESTURE_TRIPLE_TAP) ?: FloatingVolumeService.ACTION_ID_NONE,
            gestureInwardFlick = prefs.getString(FloatingVolumeService.KEY_GESTURE_INWARD_FLICK, FloatingVolumeService.DEFAULT_GESTURE_INWARD_FLICK) ?: FloatingVolumeService.ACTION_ID_MINI_SLIDER,
            gestureLockedLongPress = prefs.getString(FloatingVolumeService.KEY_GESTURE_LOCKED_LONG_PRESS, FloatingVolumeService.DEFAULT_GESTURE_LOCKED_LONG_PRESS) ?: FloatingVolumeService.ACTION_ID_NONE,
            gestureSwipeUpDiagonal = prefs.getString(FloatingVolumeService.KEY_GESTURE_SWIPE_UP_DIAGONAL, FloatingVolumeService.DEFAULT_GESTURE_SWIPE_UP_DIAGONAL) ?: FloatingVolumeService.ACTION_ID_HOME,
            gestureSwipeDownDiagonal = prefs.getString(FloatingVolumeService.KEY_GESTURE_SWIPE_DOWN_DIAGONAL, FloatingVolumeService.DEFAULT_GESTURE_SWIPE_DOWN_DIAGONAL) ?: FloatingVolumeService.ACTION_ID_BACK,
            holdToRepeat = prefs.getBoolean(FloatingVolumeService.KEY_HOLD_TO_REPEAT, true),
            autoDimSec = prefs.getInt(FloatingVolumeService.KEY_AUTO_DIM_SEC, FloatingVolumeService.DEFAULT_AUTO_DIM_SEC),
            dimOpacityPct = prefs.getInt(FloatingVolumeService.KEY_DIM_OPACITY_PCT, FloatingVolumeService.DEFAULT_DIM_OPACITY_PCT),
            volumeStep = prefs.getInt(FloatingVolumeService.KEY_VOLUME_STEP, 1),
            maxVolumeLimitPct = prefs.getInt(FloatingVolumeService.KEY_MAX_VOLUME_LIMIT_PCT, FloatingVolumeService.DEFAULT_MAX_VOLUME_LIMIT_PCT),
            swipeScrub = prefs.getBoolean(FloatingVolumeService.KEY_SWIPE_SCRUB, true),
            singleTapBehavior = prefs.getString(FloatingVolumeService.KEY_SINGLE_TAP_BEHAVIOR, FloatingVolumeService.DEFAULT_SINGLE_TAP_BEHAVIOR) ?: FloatingVolumeService.SINGLE_TAP_STEP,
            overlayDisplayMode = prefs.getString(FloatingVolumeService.KEY_DISPLAY_MODE, FloatingVolumeService.DISPLAY_MINIMAL) ?: FloatingVolumeService.DISPLAY_MINIMAL,
            handleIconStyle = prefs.getString(FloatingVolumeService.KEY_HANDLE_ICON_STYLE, FloatingVolumeService.DEFAULT_HANDLE_ICON_STYLE) ?: FloatingVolumeService.DEFAULT_HANDLE_ICON_STYLE,
            smoothFadeAnimation = prefs.getBoolean(FloatingVolumeService.KEY_SMOOTH_FADE, true),
            hideInFullscreen = prefs.getBoolean(FloatingVolumeService.KEY_HIDE_FULLSCREEN, false)
        )
    }

    private fun showPresetEditorDialog(index: Int, existing: JSONObject) {
        val dark = isDarkModeActive()
        val currentId = existing.optString("id", "preset_$index")
        val currentName = existing.optString("name", "Preset")
        val input = EditText(this).apply {
            setText(currentName)
            setTextColor(Color.parseColor(if (dark) "#F8FAFC" else "#0F172A"))
            minHeight = dpI(48)
        }
        val arr = getSavedPresetsArray()
        val canDelete = arr.length() > 1

        FerriteDialogCompat.showDialog(
            context = this,
            title = "Edit Preset: $currentName",
            customView = input,
            positiveText = "Save Current & Name",
            onPositive = {
                val nextName = input.text.toString().trim().ifEmpty { currentName }
                val curArr = getSavedPresetsArray()
                curArr.put(index, captureCurrentSettingsAsPreset(currentId, nextName))
                selectedEditPresetId = currentId
                val nextSeq = prefs.getInt(FloatingVolumeService.KEY_PRESET_APPLY_SEQ, 0) + 1
                suppressPrefReload = true
                prefs.edit()
                    .putString(KEY_ACTIVE_PRESET_ID, currentId)
                    .putInt(FloatingVolumeService.KEY_PRESET_APPLY_SEQ, nextSeq)
                    .apply()
                suppressPrefReload = false
                savePresetsArray(curArr)
                syncInlinePresetEditorViews(preserveFocusedInputs = false)
                updatePresetPriorityStatusRow()
                Toast.makeText(this, "Updated $nextName", Toast.LENGTH_SHORT).show()
            },
            neutralText = if (canDelete) "Delete" else null,
            onNeutral = if (canDelete) {
                {
                    val nextArr = JSONArray()
                    for (i in 0 until arr.length()) {
                        if (i != index) nextArr.put(arr.get(i))
                    }
                    val fallbackId = nextArr.optJSONObject(0)?.optString("id", "") ?: ""
                    if (selectedEditPresetId == currentId) {
                        selectedEditPresetId = fallbackId
                    }
                    if (prefs.getString(KEY_ACTIVE_PRESET_ID, "") == currentId) {
                        prefs.edit().putString(KEY_ACTIVE_PRESET_ID, "custom").apply()
                    }
                    cleanupDeletedPresetReferences(currentId, fallbackId)
                    savePresetsArray(nextArr)
                    syncInlinePresetEditorViews(preserveFocusedInputs = false)
                    updatePresetPriorityStatusRow()
                    Toast.makeText(this, "Deleted $currentName", Toast.LENGTH_SHORT).show()
                }
            } else null,
            negativeText = "Cancel",
            isDark = dark
        )
    }

    private fun loadSavedSettingsIntoViews() {
        syncingViews = true
        val myGen = ++syncGeneration
        renderPresetButtons()

        val deviceMode = prefs.getString(
            FloatingVolumeService.KEY_AUDIO_DEVICE_MODE,
            FloatingVolumeService.DEFAULT_AUDIO_DEVICE_MODE
        ) ?: FloatingVolumeService.DEVICE_MODE_OFF
        updateAudioDeviceModeUi(deviceMode)

        val singleTapBehavior = prefs.getString(
            FloatingVolumeService.KEY_SINGLE_TAP_BEHAVIOR,
            FloatingVolumeService.DEFAULT_SINGLE_TAP_BEHAVIOR
        )
        val opensPanelOnTap = singleTapBehavior == FloatingVolumeService.SINGLE_TAP_OPEN_PANEL
        switchSwipeScrub.isChecked =
            prefs.getBoolean(FloatingVolumeService.KEY_SWIPE_SCRUB, true)
        switchSingleTapSlider.isChecked = opensPanelOnTap
        switchSmoothFade.isChecked =
            prefs.getBoolean(FloatingVolumeService.KEY_SMOOTH_FADE, true)
        switchHideFullscreen.isChecked =
            prefs.getBoolean(FloatingVolumeService.KEY_HIDE_FULLSCREEN, false)
        switchPauseProtectedApps.isChecked =
            prefs.getBoolean(FloatingVolumeService.KEY_PAUSE_IN_PROTECTED_APPS, true)
        switchHoldRepeat.isChecked =
            prefs.getBoolean(FloatingVolumeService.KEY_HOLD_TO_REPEAT, true)
        switchAutoBoot.isChecked =
            prefs.getBoolean(FloatingVolumeService.KEY_AUTO_BOOT, false)
        switchLockPosition.isChecked =
            prefs.getBoolean(FloatingVolumeService.KEY_POSITION_LOCKED, false)
        switchEdgeSnap.isChecked =
            prefs.getBoolean(FloatingVolumeService.KEY_EDGE_SNAP_ENABLED, true)
        switchAccidentalVolumeGuard.isChecked =
            prefs.getBoolean(FloatingVolumeService.KEY_ACCIDENTAL_VOLUME_GUARD, false)
        switchRotateToast.isChecked =
            prefs.getBoolean(FloatingVolumeService.KEY_ROTATE_TOAST, true)
        switchOledPixelShift.isChecked =
            prefs.getBoolean(FloatingVolumeService.KEY_OLED_PIXEL_SHIFT, false)
        switchAvoidSafeZones.isChecked =
            prefs.getBoolean(FloatingVolumeService.KEY_AVOID_SAFE_ZONES, FloatingVolumeService.DEFAULT_AVOID_SAFE_ZONES)
        switchBrightnessHandle.isChecked =
            prefs.getBoolean(FloatingVolumeService.KEY_BRIGHTNESS_HANDLE_ENABLED, false)
        switchBrightnessInSlider.isChecked =
            prefs.getBoolean(FloatingVolumeService.KEY_SHOW_BRIGHTNESS_IN_SLIDER, true)
        switchQuietHours.isChecked =
            prefs.getBoolean(FloatingVolumeService.KEY_QUIET_HOURS_ENABLED, false)
        switchDndSync.isChecked =
            prefs.getBoolean(FloatingVolumeService.KEY_DND_SYNC_ENABLED, true)
        switchPerAppRules.isChecked =
            prefs.getBoolean(FloatingVolumeService.KEY_PER_APP_RULES_ENABLED, false)

        val bWidthDp = prefs.getInt(
            FloatingVolumeService.KEY_BRIGHTNESS_WIDTH_DP,
            FloatingVolumeService.DEFAULT_BRIGHTNESS_WIDTH_DP
        ).coerceIn(12, 40)
        seekBarBrightnessWidth.progress = bWidthDp - 12
        tvBrightnessWidthValue.text = "$bWidthDp dp"

        val bHeightDp = prefs.getInt(
            FloatingVolumeService.KEY_BRIGHTNESS_HEIGHT_DP,
            FloatingVolumeService.DEFAULT_BRIGHTNESS_HEIGHT_DP
        ).coerceIn(48, 160)
        seekBarBrightnessHeight.progress = bHeightDp - 48
        tvBrightnessHeightValue.text = "$bHeightDp dp"

        btnQuietStartTime.text = "Start: ${prefs.getString(FloatingVolumeService.KEY_QUIET_START, "22:30")}"
        btnQuietEndTime.text = "End: ${prefs.getString(FloatingVolumeService.KEY_QUIET_END, "07:00")}"

        fun idxForAction(key: String, fallback: String): Int {
            val saved = prefs.getString(key, fallback) ?: fallback
            return gestureActionIds.indexOf(saved).let { if (it >= 0) it else 0 }
        }
        spinnerGestureDoubleTap.setSelection(idxForAction(FloatingVolumeService.KEY_GESTURE_DOUBLE_TAP, "none"), false)
        spinnerGestureTripleTap.setSelection(idxForAction(FloatingVolumeService.KEY_GESTURE_TRIPLE_TAP, "none"), false)
        spinnerGestureInwardFlick.setSelection(idxForAction(FloatingVolumeService.KEY_GESTURE_INWARD_FLICK, "mini_slider"), false)
        spinnerGestureLockedLongPress.setSelection(idxForAction(FloatingVolumeService.KEY_GESTURE_LOCKED_LONG_PRESS, "none"), false)
        spinnerGestureSwipeUpDiagonal.setSelection(idxForAction(FloatingVolumeService.KEY_GESTURE_SWIPE_UP_DIAGONAL, "assistive_menu"), false)
        spinnerGestureSwipeDownDiagonal.setSelection(idxForAction(FloatingVolumeService.KEY_GESTURE_SWIPE_DOWN_DIAGONAL, "back"), false)

        switchShowAllStreamsInPanel.isChecked =
            prefs.getBoolean(FloatingVolumeService.KEY_SHOW_ALL_STREAMS, true)

        switchSmartShotEnabled.isChecked =
            prefs.getBoolean(LocalAiAgentController.KEY_AI_ORB_ENABLED, LocalAiAgentController.DEFAULT_ORB_ENABLED)
        switchOrbAutoFade.isChecked =
            prefs.getBoolean(LocalAiAgentController.KEY_AI_ORB_AUTO_FADE, LocalAiAgentController.DEFAULT_ORB_AUTO_FADE)
        switchAiAutoReadScreen.isChecked =
            prefs.getBoolean(LocalAiAgentController.KEY_AUTO_READ_SCREEN, LocalAiAgentController.DEFAULT_AUTO_READ_SCREEN)
        switchAiAllowAutomation.isChecked =
            prefs.getBoolean(LocalAiAgentController.KEY_ALLOW_AUTOMATION, LocalAiAgentController.DEFAULT_ALLOW_AUTOMATION)
        switchAiAutoSpeak.isChecked =
            prefs.getBoolean(LocalAiAgentController.KEY_AUTO_SPEAK_SUMMARY, LocalAiAgentController.DEFAULT_AUTO_SPEAK_SUMMARY)
        refreshAiModelManagerUi()

        switchShotMagnifier.isChecked =
            prefs.getBoolean(SmartScreenshotController.KEY_MAGNIFIER_ENABLED, SmartScreenshotController.DEFAULT_MAGNIFIER_ENABLED)
        val orbSizeDp = prefs.getInt(
            LocalAiAgentController.KEY_AI_ORB_SIZE_DP,
            LocalAiAgentController.DEFAULT_ORB_SIZE_DP
        ).coerceIn(40, 60)
        seekBarOrbSize.progress = orbSizeDp - 40
        tvOrbSizeValue.text = "${orbSizeDp}dp"
        val orbOpPct = prefs.getInt(
            LocalAiAgentController.KEY_AI_ORB_OPACITY,
            LocalAiAgentController.DEFAULT_ORB_OPACITY
        ).coerceIn(25, 100)
        seekBarOrbOpacity.progress = orbOpPct - 25
        tvOrbOpacityValue.text = "$orbOpPct%"

        switchOrbAnimAwake.isChecked = prefs.getBoolean(
            LocalAiAgentController.KEY_AI_ORB_ANIM_AWAKE,
            LocalAiAgentController.DEFAULT_ORB_ANIM_AWAKE
        )
        val shotBorderDp = prefs.getInt(
            SmartScreenshotController.KEY_DEFAULT_BORDER_DP,
            SmartScreenshotController.DEFAULT_BORDER_WIDTH_DP
        ).coerceIn(0, 16)
        seekBarShotBorderWidth.progress = shotBorderDp
        tvShotBorderWidthValue.text = "${shotBorderDp}dp"
        val shotCornerDp = prefs.getInt(
            SmartScreenshotController.KEY_DEFAULT_CORNER_RADIUS_DP,
            SmartScreenshotController.DEFAULT_CORNER_RADIUS_DP
        ).coerceIn(0, 48)
        seekBarShotCornerRadius.progress = shotCornerDp
        tvShotCornerRadiusValue.text = "${shotCornerDp}dp"
        switchShotSolidBg.isChecked =
            prefs.getString(SmartScreenshotController.KEY_SAVE_FORMAT, SmartScreenshotController.DEFAULT_SAVE_FORMAT) ==
                SmartScreenshotController.FORMAT_PNG_SOLID
        switchShotKeepProjectionAlive.isChecked =
            prefs.getBoolean(
                SmartScreenshotController.KEY_KEEP_PROJECTION_ALIVE,
                SmartScreenshotController.DEFAULT_KEEP_PROJECTION_ALIVE
            )
        refreshSmartShotSessionStatusUi()

        switchExtraDim.isChecked =
            prefs.getBoolean(FloatingVolumeService.KEY_EXTRA_DIM_ENABLED, false)
        val extraDimOp = prefs.getInt(
            FloatingVolumeService.KEY_EXTRA_DIM_OPACITY_PCT,
            FloatingVolumeService.DEFAULT_EXTRA_DIM_OPACITY_PCT
        ).coerceIn(5, 85)
        seekBarExtraDimOpacity.progress = extraDimOp - 5
        tvExtraDimOpacityValue.text = "$extraDimOp%"
        val extraDimWarm = prefs.getInt(
            FloatingVolumeService.KEY_EXTRA_DIM_WARMTH_PCT,
            FloatingVolumeService.DEFAULT_EXTRA_DIM_WARMTH_PCT
        ).coerceIn(0, 100)
        seekBarExtraDimWarmth.progress = extraDimWarm
        tvExtraDimWarmthValue.text = "$extraDimWarm%"

        switchBtDeviceRules.isChecked =
            prefs.getBoolean(FloatingVolumeService.KEY_BT_DEVICE_RULES_ENABLED, true)
        switchEqEnabled.isChecked =
            prefs.getBoolean(FloatingVolumeService.KEY_EQ_ENABLED, true)
        val eqBass = prefs.getInt(FloatingVolumeService.KEY_EQ_BASS_BOOST_PCT, 20).coerceIn(0, 100)
        seekBarEqBassBoost.progress = eqBass
        tvEqBassValue.text = "$eqBass%"
        switchClipboardVaultEnabled.isChecked =
            prefs.getBoolean(FloatingVolumeService.KEY_CLIPBOARD_VAULT_ENABLED, true)
        switchEdgeGestures.isChecked =
            prefs.getBoolean(FloatingVolumeService.KEY_EDGE_GESTURES_ENABLED, true)
        switchAssistiveMenu.isChecked =
            prefs.getBoolean(FloatingVolumeService.KEY_ASSISTIVE_MENU_ENABLED, true)
        switchSleepTimerFade.isChecked =
            prefs.getBoolean(FloatingVolumeService.KEY_SLEEP_TIMER_FADE_AUDIO, true)

        val maxLimit = prefs.getInt(
            FloatingVolumeService.KEY_MAX_VOLUME_LIMIT_PCT,
            FloatingVolumeService.DEFAULT_MAX_VOLUME_LIMIT_PCT
        ).coerceIn(30, 100)
        seekBarMaxLimit.progress = maxLimit - 30
        tvMaxLimitValue.text = "$maxLimit%"

        val dimOpacity = prefs.getInt(
            FloatingVolumeService.KEY_DIM_OPACITY_PCT,
            FloatingVolumeService.DEFAULT_DIM_OPACITY_PCT
        ).coerceIn(0, 50)
        seekBarDimOpacity.progress = dimOpacity
        tvDimOpacityValue.text = "$dimOpacity%"

        val widthDp = prefs.getInt(
            FloatingVolumeService.KEY_WIDTH_DP,
            FloatingVolumeService.DEFAULT_WIDTH_DP
        ).coerceIn(MIN_WIDTH_DP, MAX_WIDTH_DP)

        val heightDp = prefs.getInt(
            FloatingVolumeService.KEY_HEIGHT_DP,
            FloatingVolumeService.DEFAULT_HEIGHT_DP
        ).coerceIn(MIN_HEIGHT_DP, MAX_HEIGHT_DP)

        val transparencyPct = prefs.getInt(
            FloatingVolumeService.KEY_TRANSPARENCY_PCT,
            FloatingVolumeService.DEFAULT_TRANSPARENCY_PCT
        ).coerceIn(MIN_ALPHA_PCT, MAX_ALPHA_PCT)

        val colorInt = prefs.getInt(
            FloatingVolumeService.KEY_OVERLAY_COLOR,
            FloatingVolumeService.DEFAULT_COLOR
        )

        seekBarWidth.max = MAX_WIDTH_DP - MIN_WIDTH_DP
        seekBarWidth.progress = widthDp - MIN_WIDTH_DP
        tvWidthValue.text = "$widthDp dp"

        seekBarHeight.max = MAX_HEIGHT_DP - MIN_HEIGHT_DP
        seekBarHeight.progress = heightDp - MIN_HEIGHT_DP
        tvHeightValue.text = "$heightDp dp"

        seekBarTransparency.max = MAX_ALPHA_PCT - MIN_ALPHA_PCT
        seekBarTransparency.progress = transparencyPct - MIN_ALPHA_PCT
        tvTransparencyValue.text = "$transparencyPct%"

        orientTargetLandscape =
            resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

        applyColorToPickerViews(colorInt)
        updateCurrentOrientationLabel()
        refreshSavedPositionsText()
        syncPositionSlidersForSelectedTarget()
        refreshAllSegmentedPills()
        refreshDevicePresetSpinners()
        renderPerAppRules()
        renderBtDeviceRules()
        updateAssistiveSummaryUi()
        updateEqSummaryUi()
        updatePresetPriorityStatusRow()
        syncInlinePresetEditorViews(preserveFocusedInputs = true)
        refreshBackupRollbackUi()
        spinnerQuietPreset.post {
            if (myGen == syncGeneration) {
                syncingViews = false
            }
        }
    }

    private fun markCustomPresetAndApply(applyBlock: (SharedPreferences.Editor) -> Unit) {
        suppressPrefReload = true
        val editor = prefs.edit()
        val wasPreset = prefs.getString(KEY_ACTIVE_PRESET_ID, "") != "custom"
        if (wasPreset) {
            editor.putString(KEY_ACTIVE_PRESET_ID, "custom")
        }
        applyBlock(editor)
        editor.apply()
        suppressPrefReload = false
        if (wasPreset) {
            renderPresetButtons()
            updatePresetPriorityStatusRow()
        }
    }

    private fun setupListeners() {
        tabHome.setOnClickListener { selectSlide(0) }
        tabChat.setOnClickListener { selectSlide(1) }
        tabModels.setOnClickListener { selectSlide(2) }
        tabCustomize.setOnClickListener { selectSlide(3) }
        tabMore.setOnClickListener { selectSlide(4) }
        btnStorageModels.setOnClickListener { selectStorageSubTab(0) }
        btnStorageSystemTools.setOnClickListener { selectStorageSubTab(1) }
        btnStorageZArchiver.setOnClickListener { selectStorageSubTab(2) }
        btnCustomizeHandle.setOnClickListener { selectCustomizeSubTab(0) }
        btnCustomizeOrbs.setOnClickListener { selectCustomizeSubTab(1) }
        btnCustomizePanel.setOnClickListener { selectCustomizeSubTab(2) }
        btnMoreSettings.setOnClickListener { selectMoreSubTab(0) }
        btnMorePermissions.setOnClickListener { selectMoreSubTab(1) }
        layoutHeaderInfo.setOnClickListener { openMorePermissions() }
        tvHeaderStatus.setOnClickListener { openMorePermissions() }
        layoutGameModePillHit.setOnClickListener {
            showQuickPresetSwitcherSheet()
        }
        layoutGameModePillHit.setOnLongClickListener {
            GameHubActivity.toggleGamingPreset(this)
            refreshGameHubHeaderUi()
            updatePresetPriorityStatusRow()
            true
        }
        layoutHeaderSearchHit.setOnClickListener {
            openHeaderSearchSheet()
        }
        layoutHeaderVoiceLabHit.setOnClickListener {
            val ctrl = voiceLabController ?: VoiceLabController(
                activity = this,
                appLockManagerProvider = { appLockManager },
                onRequestAudioPermission = {
                    voiceLabAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            ).also { voiceLabController = it }
            ctrl.show()
        }
        layoutSketchHit.setOnClickListener {
            if (AppLockManager.isDuressSessionActive()) {
                FerriteBannerHost.show(this, "Unavailable in this session", tone = FerriteBannerHost.Tone.WARNING, isDark = isDarkModeActive())
                return@setOnClickListener
            }
            guardModuleAccess(AppLockManager.MOD_SKETCH) {
                startActivity(Intent(this, SketchMiniActivity::class.java))
            }
        }
        layoutGameHubHit.setOnClickListener {
            if (AppLockManager.isDuressSessionActive()) {
                FerriteBannerHost.show(this, "Unavailable in this session", tone = FerriteBannerHost.Tone.WARNING, isDark = isDarkModeActive())
                return@setOnClickListener
            }
            guardModuleAccess(AppLockManager.MOD_GAME_HUB) {
                startActivity(Intent(this, GameHubActivity::class.java))
            }
        }
        layoutHeaderEnginePill.setOnClickListener {
            val sleepRem = SleepTimerActions.getRemainingMs(prefs)
            if (sleepRem > 0L) {
                showQuickSleepTimerSheet()
            } else {
                selectSlide(2)
                selectStorageSubTab(0)
                storageHubController?.switchTab(StorageHubSubTab.MODELS)
            }
        }
        layoutHeaderEnginePill.setOnLongClickListener {
            val sleepRem = SleepTimerActions.getRemainingMs(prefs)
            if (sleepRem > 0L) {
                SleepTimerActions.cancel(this)
                refreshHeaderTelemetry()
                FerriteBannerHost.show(this, "Sleep timer cancelled", tone = FerriteBannerHost.Tone.INFO, isDark = isDarkModeActive())
                true
            } else if (BuildConfig.IS_FULL_EDITION && MemoryCoordinator.idleAiModelRamGb(this) > 0f) {
                AsmModelOrchestrator.getInstance(this).onTrimMemory(TrimMemoryCompat.LEVEL_COMPLETE)
                refreshHeaderTelemetry()
                FerriteBannerHost.show(this, "Unloading idle AI model", tone = FerriteBannerHost.Tone.INFO, isDark = isDarkModeActive())
                true
            } else {
                false
            }
        }

        // Progressive Disclosure: Thumb-Zone Bottom Sheets (All 7 Secondary Sections)
        rowSheetBtRules.setOnClickListener {
            openSectionBottomSheet(
                title = "Bluetooth Device Rules",
                subtitle = "Per-headset volume, preset & EQ automation",
                contentView = sheetContentBtRules
            )
        }
        rowSheetAppExclusionsFromHandle.setOnClickListener {
            openSectionBottomSheet(
                title = "App Exclusions & Per-App Rules",
                subtitle = "Auto-hide in YouTube, games & photo editors or apply presets",
                contentView = sheetContentPerAppRules
            )
        }
        rowSheetPerAppRules.setOnClickListener {
            openSectionBottomSheet(
                title = "App Exclusions & Per-App Rules",
                subtitle = "Auto-hide overlay or switch presets per foreground app",
                contentView = sheetContentPerAppRules
            )
        }
        rowSheetAdvHandle.setOnClickListener {
            openSectionBottomSheet(
                title = "Advanced Handle & Edge Controls",
                subtitle = "Idle Auto-Dim, OLED shift, Brightness edge tab & saved spots",
                contentView = sheetContentAdvHandle
            )
        }
        rowSheetAdvOrbs.setOnClickListener {
            openSectionBottomSheet(
                title = "Agent Behavior & Smart Screenshot",
                subtitle = "Motion reactivity, sleep fade/shrink, search & cutout capture",
                contentView = sheetContentAdvOrbs
            )
        }
        rowSheetEq.setOnClickListener {
            openSectionBottomSheet(
                title = "5-Band Equalizer & Bass Boost",
                subtitle = "Lazy hardware EQ activated only when opened or triggered",
                contentView = sheetContentEq
            )
        }
        rowSheetClipboardVault.setOnClickListener {
            guardModuleAccess(AppLockManager.MOD_CLIPBOARD_VAULT) {
                openSectionBottomSheet(
                    title = "Focus-Safe Clipboard Vault",
                    subtitle = "Save and pin snippets inside the Tool Hub Clips tab",
                    contentView = sheetContentClipboard
                )
            }
        }
        rowSheetAssistiveMenu.setOnClickListener {
            openSectionBottomSheet(
                title = "Assistive Touch Quick Menu",
                subtitle = "Torch, lock screen, screenshot and navigation shortcuts",
                contentView = sheetContentAssistive
            )
        }
        rowSheetBackupRestore.setOnClickListener {
            refreshBackupRollbackUi()
            openSectionBottomSheet(
                title = "Backup & Restore JSON",
                subtitle = "Export, validate & restore settings with 1-tap rollback",
                contentView = sheetContentBackup
            )
        }
        btnResetAllDefaults.setOnClickListener {
            confirmAndResetAllDefaults()
        }

        btnHomeEnableAccessibility.setOnClickListener { requestAccessibilityPermission() }

        layoutHeaderServiceHit.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            if (!Settings.canDrawOverlays(this)) {
                openMorePermissions()
                requestOverlayPermissionIfNeeded()
                updateHeaderServicePill()
                return@setOnClickListener
            }
            if (FloatingVolumeService.isInstanceRunning) {
                prefs.edit().putBoolean(FloatingVolumeService.KEY_USER_WANTED_SERVICE_RUNNING, false).apply()
                stopService(Intent(this, FloatingVolumeService::class.java))
                updateServiceButtonsUi()
                homeDashboardController?.refresh()
                FloatingVolumeWidgetProvider.requestRefresh(this)
                FloatingSleepTimerWidgetProvider.requestRefresh(this)
            } else {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(
                        this,
                        Manifest.permission.POST_NOTIFICATIONS
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    launchFloatingService()
                    updateServiceButtonsUi()
                    homeDashboardController?.refresh()
                    FloatingVolumeWidgetProvider.requestRefresh(this)
                    FloatingSleepTimerWidgetProvider.requestRefresh(this)
                }
            }
        }
        layoutHeaderServiceHit.setOnLongClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            showQuickServiceSheet()
            true
        }

        layoutAppLockHit.setOnClickListener {
            handleAppLockSingleTap()
        }

        layoutAppLockHit.setOnLongClickListener {
            handleAppLockLongPress()
            true
        }

        btnEditPresets.setOnClickListener {
            presetEditorExpanded = !presetEditorExpanded
            layoutPresetManage.visibility = if (presetEditorExpanded) View.VISIBLE else View.GONE
            if (presetEditorExpanded) {
                syncInlinePresetEditorViews(preserveFocusedInputs = false)
            }
            applyThemeAwareButtonSkins()
        }

        btnSaveCurrentToPreset.setOnClickListener {
            val entry = resolveEditedPresetEntry() ?: return@setOnClickListener
            val idx = entry.first
            val existing = entry.second
            val currentId = existing.optString("id", "preset_$idx")
            val currentName = etEditPresetName.text.toString().trim().ifEmpty {
                existing.optString("name", "Preset")
            }
            val arr = getSavedPresetsArray()
            val updated = captureCurrentSettingsAsPreset(currentId, currentName)
            arr.put(idx, updated)
            val nextSeq = prefs.getInt(FloatingVolumeService.KEY_PRESET_APPLY_SEQ, 0) + 1
            suppressPrefReload = true
            prefs.edit()
                .putString(KEY_ACTIVE_PRESET_ID, currentId)
                .putInt(FloatingVolumeService.KEY_PRESET_APPLY_SEQ, nextSeq)
                .apply()
            suppressPrefReload = false
            savePresetsArray(arr)
            syncInlinePresetEditorViews(preserveFocusedInputs = false)
            updatePresetPriorityStatusRow()
            Toast.makeText(this, "Saved current settings to $currentName", Toast.LENGTH_SHORT).show()
        }

        btnDeletePresetInline.setOnClickListener {
            val arr = getSavedPresetsArray()
            if (arr.length() <= 1) return@setOnClickListener
            val entry = resolveEditedPresetEntry() ?: return@setOnClickListener
            val removedIdx = entry.first
            val removedName = entry.second.optString("name", "Preset")
            val removedId = entry.second.optString("id", "")
            val nextArr = JSONArray()
            for (i in 0 until arr.length()) {
                if (i != removedIdx) nextArr.put(arr.get(i))
            }
            val fallbackId = nextArr.optJSONObject(0)?.optString("id", "") ?: ""
            selectedEditPresetId = fallbackId
            if (prefs.getString(KEY_ACTIVE_PRESET_ID, "") == removedId) {
                prefs.edit().putString(KEY_ACTIVE_PRESET_ID, "custom").apply()
            }
            cleanupDeletedPresetReferences(removedId, fallbackId)
            savePresetsArray(nextArr)
            syncInlinePresetEditorViews(preserveFocusedInputs = false)
            updatePresetPriorityStatusRow()
            Toast.makeText(this, "Deleted $removedName", Toast.LENGTH_SHORT).show()
        }

        etEditPresetName.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (syncingInlinePresetEditor) return
                val nextName = s?.toString() ?: ""
                if (nextName.trim().isEmpty()) return
                updateEditedPresetInPlace(applyLiveToOverlay = false, preserveFocusedInputs = true) { obj ->
                    obj.put("name", nextName.trim())
                }
            }
        })

        spinnerEditPresetSingleTap.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (syncingInlinePresetEditor || position !in inlineSingleTapIds.indices) return
                val nextTap = inlineSingleTapIds[position]
                updateEditedPresetInPlace(applyLiveToOverlay = true, preserveFocusedInputs = true) { obj ->
                    obj.put("singleTapBehavior", nextTap)
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        spinnerEditPresetIcon.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (syncingInlinePresetEditor || position !in inlineIconIds.indices) return
                val nextIcon = inlineIconIds[position]
                updateEditedPresetInPlace(applyLiveToOverlay = true, preserveFocusedInputs = true) { obj ->
                    obj.put("handleIconStyle", nextIcon)
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        fun commitOpacityInput(clearFocusAfter: Boolean) {
            val clamped = (etEditPresetOpacity.text.toString().trim().toIntOrNull() ?: 80).coerceIn(0, 100)
            syncingInlinePresetEditor = true
            if (etEditPresetOpacity.text.toString() != clamped.toString()) {
                etEditPresetOpacity.setText(clamped.toString())
                etEditPresetOpacity.setSelection(etEditPresetOpacity.text.length)
            }
            syncingInlinePresetEditor = false
            updateEditedPresetInPlace(applyLiveToOverlay = true, preserveFocusedInputs = !clearFocusAfter) { obj ->
                obj.put("transparencyPct", clamped)
            }
            if (clearFocusAfter) etEditPresetOpacity.clearFocus()
        }

        etEditPresetOpacity.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (syncingInlinePresetEditor) return
                val raw = s?.toString()?.trim() ?: return
                val valInt = raw.toIntOrNull() ?: return
                if (valInt !in 0..100) return
                updateEditedPresetInPlace(applyLiveToOverlay = true, preserveFocusedInputs = true) { obj ->
                    obj.put("transparencyPct", valInt)
                }
            }
        })
        etEditPresetOpacity.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                commitOpacityInput(clearFocusAfter = true)
                true
            } else false
        }
        etEditPresetOpacity.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus && !syncingInlinePresetEditor) {
                commitOpacityInput(clearFocusAfter = false)
            }
        }

        fun commitMaxCapInput(clearFocusAfter: Boolean) {
            val clamped = (etEditPresetMaxCap.text.toString().trim().toIntOrNull() ?: 100).coerceIn(30, 100)
            syncingInlinePresetEditor = true
            if (etEditPresetMaxCap.text.toString() != clamped.toString()) {
                etEditPresetMaxCap.setText(clamped.toString())
                etEditPresetMaxCap.setSelection(etEditPresetMaxCap.text.length)
            }
            syncingInlinePresetEditor = false
            updateEditedPresetInPlace(applyLiveToOverlay = true, preserveFocusedInputs = !clearFocusAfter) { obj ->
                obj.put("maxVolumeLimitPct", clamped)
            }
            if (clearFocusAfter) etEditPresetMaxCap.clearFocus()
        }

        etEditPresetMaxCap.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (syncingInlinePresetEditor) return
                val raw = s?.toString()?.trim() ?: return
                val valInt = raw.toIntOrNull() ?: return
                if (valInt !in 30..100) return
                updateEditedPresetInPlace(applyLiveToOverlay = true, preserveFocusedInputs = true) { obj ->
                    obj.put("maxVolumeLimitPct", valInt)
                }
            }
        })
        etEditPresetMaxCap.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                commitMaxCapInput(clearFocusAfter = true)
                true
            } else false
        }
        etEditPresetMaxCap.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus && !syncingInlinePresetEditor) {
                commitMaxCapInput(clearFocusAfter = false)
            }
        }

        btnEditPresetColor.setOnClickListener {
            val entry = resolveEditedPresetEntry() ?: return@setOnClickListener
            val hex = entry.second.optString("colorHex", "#2563EB")
            val parsed = try { Color.parseColor(hex) } catch (_: Exception) { FloatingVolumeService.DEFAULT_COLOR }
            showInlinePresetColorDialog(parsed) { pickedHex ->
                updateEditedPresetInPlace(applyLiveToOverlay = true, preserveFocusedInputs = false) { obj ->
                    obj.put("colorHex", pickedHex)
                }
                syncInlinePresetEditorViews(preserveFocusedInputs = false)
            }
        }

        btnAddPresetInline.setOnClickListener {
            val arr = getSavedPresetsArray()
            val name = etNewPresetName.text.toString().trim().ifEmpty { "Custom ${arr.length() + 1}" }
            val newId = "custom_${System.currentTimeMillis()}"
            arr.put(captureCurrentSettingsAsPreset(newId, name))
            selectedEditPresetId = newId
            val nextSeq = prefs.getInt(FloatingVolumeService.KEY_PRESET_APPLY_SEQ, 0) + 1
            suppressPrefReload = true
            prefs.edit()
                .putString(KEY_ACTIVE_PRESET_ID, newId)
                .putInt(FloatingVolumeService.KEY_PRESET_APPLY_SEQ, nextSeq)
                .apply()
            suppressPrefReload = false
            etNewPresetName.setText("")
            savePresetsArray(arr)
            syncInlinePresetEditorViews(preserveFocusedInputs = false)
            updatePresetPriorityStatusRow()
            Toast.makeText(this, "Added $name", Toast.LENGTH_SHORT).show()
        }

        btnDeviceOff.setOnClickListener {
            prefs.edit().putString(FloatingVolumeService.KEY_AUDIO_DEVICE_MODE, FloatingVolumeService.DEVICE_MODE_OFF).apply()
            updateAudioDeviceModeUi(FloatingVolumeService.DEVICE_MODE_OFF)
        }
        btnDeviceAuto.setOnClickListener {
            prefs.edit().putString(FloatingVolumeService.KEY_AUDIO_DEVICE_MODE, FloatingVolumeService.DEVICE_MODE_AUTO).apply()
            updateAudioDeviceModeUi(FloatingVolumeService.DEVICE_MODE_AUTO)
        }
        btnDeviceToast.setOnClickListener {
            prefs.edit().putString(FloatingVolumeService.KEY_AUDIO_DEVICE_MODE, FloatingVolumeService.DEVICE_MODE_TOAST).apply()
            updateAudioDeviceModeUi(FloatingVolumeService.DEVICE_MODE_TOAST)
        }

        spinnerHeadphonePreset.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (syncingViews || position !in presetIdsCache.indices) return
                prefs.edit().putString(FloatingVolumeService.KEY_HEADPHONE_PRESET_ID, presetIdsCache[position]).apply()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        spinnerSpeakerPreset.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (syncingViews || position !in presetIdsCache.indices) return
                prefs.edit().putString(FloatingVolumeService.KEY_SPEAKER_PRESET_ID, presetIdsCache[position]).apply()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        switchBtDeviceRules.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(FloatingVolumeService.KEY_BT_DEVICE_RULES_ENABLED, isChecked).apply()
            updatePresetPriorityStatusRow()
        }

        btnAddBtDeviceRule.setOnClickListener {
            showBtDeviceRuleDialog(editIndex = null, existing = null)
        }

        listOf(
            btnDisplayMinimal to FloatingVolumeService.DISPLAY_MINIMAL,
            btnDisplayBadge to FloatingVolumeService.DISPLAY_PERCENT_BADGE
        ).forEach { (btn, mode) ->
            btn.setOnClickListener {
                markCustomPresetAndApply { it.putString(FloatingVolumeService.KEY_DISPLAY_MODE, mode) }
                updateDisplayModeButtonsUi()
            }
        }

        listOf(
            btnHapticOff to FloatingVolumeService.HAPTIC_OFF,
            btnHapticLight to FloatingVolumeService.HAPTIC_LIGHT,
            btnHapticMedium to FloatingVolumeService.HAPTIC_MEDIUM,
            btnHapticStrong to FloatingVolumeService.HAPTIC_STRONG
        ).forEach { (btn, strength) ->
            btn.setOnClickListener {
                markCustomPresetAndApply { it.putString(FloatingVolumeService.KEY_HAPTIC_STRENGTH, strength) }
                updateHapticStrengthButtonsUi()
            }
        }

        switchSwipeScrub.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            markCustomPresetAndApply { it.putBoolean(FloatingVolumeService.KEY_SWIPE_SCRUB, isChecked) }
        }

        switchSingleTapSlider.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            val mode = if (isChecked) FloatingVolumeService.SINGLE_TAP_OPEN_PANEL else FloatingVolumeService.SINGLE_TAP_STEP
            markCustomPresetAndApply { it.putString(FloatingVolumeService.KEY_SINGLE_TAP_BEHAVIOR, mode) }
            updateSingleTapButtonsUi()
        }

        switchSmoothFade.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            markCustomPresetAndApply { it.putBoolean(FloatingVolumeService.KEY_SMOOTH_FADE, isChecked) }
        }

        switchHideFullscreen.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            markCustomPresetAndApply { it.putBoolean(FloatingVolumeService.KEY_HIDE_FULLSCREEN, isChecked) }
        }

        switchPauseProtectedApps.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(FloatingVolumeService.KEY_PAUSE_IN_PROTECTED_APPS, isChecked).apply()
        }

        btnResetPresets.setOnClickListener {
            FerriteDialogCompat.showDialog(
                context = this,
                title = "Reset Built-In Presets?",
                message = "This will restore Gaming, Bedtime, and Stealth to default values and remove custom presets.",
                positiveText = "Reset",
                positiveDestructive = true,
                onPositive = {
                    val defaults = buildDefaultPresetsArray()
                    selectedEditPresetId = defaults.optJSONObject(0)?.optString("id", "gaming")
                    prefs.edit().putString(KEY_ACTIVE_PRESET_ID, "custom").apply()
                    savePresetsArray(defaults)
                    syncInlinePresetEditorViews(preserveFocusedInputs = false)
                    updatePresetPriorityStatusRow()
                    Toast.makeText(this, "Restored default presets", Toast.LENGTH_SHORT).show()
                },
                negativeText = "Cancel",
                isDark = isDarkModeActive()
            )
        }

        btnExportBackup.setOnClickListener {
            showBackupExportOptionsDialog()
        }

        btnImportBackup.setOnClickListener {
            importBackupLauncher.launch(arrayOf("application/json", "*/*"))
        }

        btnUndoBackupRestore.setOnClickListener {
            undoLastBackupRestore()
        }

        switchHoldRepeat.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            markCustomPresetAndApply { it.putBoolean(FloatingVolumeService.KEY_HOLD_TO_REPEAT, isChecked) }
        }

        switchAutoBoot.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(FloatingVolumeService.KEY_AUTO_BOOT, isChecked).apply()
            if (isChecked && !isBackgroundAutostartGranted()) {
                Toast.makeText(
                    this,
                    "Tip: Grant Background Autostart permission on Permissions tab",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        layoutPresetStatusRow.setOnClickListener {
            openRulePrecedenceSheet()
        }

        switchLockPosition.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(FloatingVolumeService.KEY_POSITION_LOCKED, isChecked).apply()
        }

        switchEdgeSnap.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(FloatingVolumeService.KEY_EDGE_SNAP_ENABLED, isChecked).apply()
        }

        switchAccidentalVolumeGuard.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(FloatingVolumeService.KEY_ACCIDENTAL_VOLUME_GUARD, isChecked).apply()
        }

        switchRotateToast.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(FloatingVolumeService.KEY_ROTATE_TOAST, isChecked).apply()
        }

        listOf(
            btnStreamMusic to FloatingVolumeService.STREAM_MUSIC,
            btnStreamRing to FloatingVolumeService.STREAM_RING,
            btnStreamAlarm to FloatingVolumeService.STREAM_ALARM,
            btnStreamVoice to FloatingVolumeService.STREAM_VOICE
        ).forEach { (btn, stream) ->
            btn.setOnClickListener {
                markCustomPresetAndApply { it.putString(FloatingVolumeService.KEY_AUDIO_STREAM, stream) }
                updateStreamButtonsUi()
            }
        }

        listOf(
            btnStep1 to 1,
            btnStep2 to 2,
            btnStep3 to 3,
            btnStep5 to 5
        ).forEach { (btn, step) ->
            btn.setOnClickListener {
                markCustomPresetAndApply { it.putInt(FloatingVolumeService.KEY_VOLUME_STEP, step) }
                updateStepSizeButtonsUi()
            }
        }

        bindPrecisionSlider(seekBarMaxLimit, R.id.btnMinusMaxLimit, R.id.btnPlusMaxLimit) { progress, commit ->
            val pct = 30 + progress
            tvMaxLimitValue.text = "$pct%"
            if (commit) {
                markCustomPresetAndApply { it.putInt(FloatingVolumeService.KEY_MAX_VOLUME_LIMIT_PCT, pct) }
            }
        }

        listOf(
            btnDimOff to 0,
            btnDim3s to 3,
            btnDim5s to 5,
            btnDim10s to 10
        ).forEach { (btn, seconds) ->
            btn.setOnClickListener {
                markCustomPresetAndApply { it.putInt(FloatingVolumeService.KEY_AUTO_DIM_SEC, seconds) }
                updateAutoDimButtonsUi()
                refreshDrillDownScents()
            }
        }

        bindPrecisionSlider(seekBarDimOpacity, R.id.btnMinusDimOpacity, R.id.btnPlusDimOpacity) { progress, commit ->
            tvDimOpacityValue.text = "$progress%"
            if (commit) {
                markCustomPresetAndApply { it.putInt(FloatingVolumeService.KEY_DIM_OPACITY_PCT, progress) }
            }
        }

        btnOverlayPermission.setOnClickListener {
            requestOverlayPermissionIfNeeded()
        }

        btnAutostartPermission.setOnClickListener {
            prefs.edit().putBoolean(FloatingVolumeService.KEY_OEM_AUTOSTART_CONFIRMED, true).apply()
            requestBackgroundAutostartPermission()
            moreTabController?.refresh()
        }

        btnWriteSettingsPermission.setOnClickListener {
            requestWriteSettingsPermissionIfNeeded()
        }

        btnUsageAccessPermission.setOnClickListener {
            requestUsageAccessPermissionIfNeeded()
        }

        btnAccessibilityPermission.setOnClickListener {
            requestAccessibilityPermission()
        }

        btnOpenAppInfoRestricted.setOnClickListener {
            markTemporarySettingsPause()
            try {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                )
                Toast.makeText(
                    this,
                    "Tap ⋮ (top-right) -> Allow restricted settings & turn off 'Pause app if unused'",
                    Toast.LENGTH_LONG
                ).show()
            } catch (_: Exception) {
                Toast.makeText(
                    this,
                    "Could not open App Info directly. Open Android Settings → Apps → Ferrite manually.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        btnAccessibilityBatteryFix.setOnClickListener {
            requestBackgroundAutostartPermission()
        }

        btnMicPermission.setOnClickListener {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }

        btnCameraPermission.setOnClickListener {
            pendingCameraOcrLaunch = false
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }

        btnBtPermission.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                btPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                updatePermissionUi()
                Toast.makeText(this, "Bluetooth Connect does not require runtime permission on this Android version", Toast.LENGTH_SHORT).show()
            }
        }

        btnToggleOemTips.setOnClickListener {
            oemTipsExpanded = !oemTipsExpanded
            layoutOemTipsBody.visibility = if (oemTipsExpanded) View.VISIBLE else View.GONE
            btnToggleOemTips.text = if (oemTipsExpanded) {
                "OEM Battery & Restricted Settings Tips ▴"
            } else {
                "OEM Battery & Restricted Settings Tips ▾"
            }
        }

        switchOledPixelShift.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(FloatingVolumeService.KEY_OLED_PIXEL_SHIFT, isChecked).apply()
        }

        switchAvoidSafeZones.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(FloatingVolumeService.KEY_AVOID_SAFE_ZONES, isChecked).apply()
        }

        switchBrightnessHandle.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(FloatingVolumeService.KEY_BRIGHTNESS_HANDLE_ENABLED, isChecked).apply()
            if (isChecked && !Settings.System.canWrite(this)) {
                Toast.makeText(this, "Grant Modify System Settings to control brightness", Toast.LENGTH_LONG).show()
                openMorePermissions()
            }
        }

        switchBrightnessInSlider.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(FloatingVolumeService.KEY_SHOW_BRIGHTNESS_IN_SLIDER, isChecked).apply()
        }

        fun setBrightnessSide(left: Boolean) {
            val isLand = orientTargetLandscape
            val (maxBX, _) = getMaxBrightnessBoundsForOrientation(isLand)
            val (safeMinBX, safeMaxBX) = getSafeXRangeForOrientation(isLand, maxBX)
            val targetBX = if (left) safeMinBX else safeMaxBX
            updatingPositionSliders = true
            prefs.edit().apply {
                if (isLand) {
                    putInt(FloatingVolumeService.KEY_BRIGHTNESS_POS_X_LANDSCAPE, targetBX)
                } else {
                    putInt(FloatingVolumeService.KEY_BRIGHTNESS_POS_X_PORTRAIT, targetBX)
                }
                apply()
            }
            updatingPositionSliders = false
            updateBrightSideButtonsUi()
            updateOrientationPreviewBox()
        }
        btnBrightLeft.setOnClickListener { setBrightnessSide(true) }
        btnBrightRight.setOnClickListener { setBrightnessSide(false) }

        bindPrecisionSlider(seekBarBrightnessWidth, R.id.btnMinusBrightnessWidth, R.id.btnPlusBrightnessWidth) { progress, commit ->
            val w = 12 + progress
            tvBrightnessWidthValue.text = "$w dp"
            if (commit) {
                prefs.edit().putInt(FloatingVolumeService.KEY_BRIGHTNESS_WIDTH_DP, w).apply()
                snapAllOrientationsToEdgeIfNeeded()
            }
        }

        bindPrecisionSlider(seekBarBrightnessHeight, R.id.btnMinusBrightnessHeight, R.id.btnPlusBrightnessHeight) { progress, commit ->
            val h = 48 + progress
            tvBrightnessHeightValue.text = "$h dp"
            if (commit) {
                prefs.edit().putInt(FloatingVolumeService.KEY_BRIGHTNESS_HEIGHT_DP, h).apply()
            }
        }

        val brightSwatches = mapOf(
            R.id.btnBrightAmber to Color.parseColor("#F59E0B"),
            R.id.btnBrightCyan to Color.parseColor("#06B6D4"),
            R.id.btnBrightEmerald to Color.parseColor("#10B981"),
            R.id.btnBrightWhite to Color.parseColor("#F8FAFC")
        )
        brightSwatches.forEach { (btnId, colorInt) ->
            findViewById<Button>(btnId).setOnClickListener {
                prefs.edit().putInt(FloatingVolumeService.KEY_BRIGHTNESS_COLOR, colorInt).apply()
                updateBrightColorSwatchesUi()
            }
        }

        fun bindGestureSpinner(spinner: Spinner, prefKey: String) {
            spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    if (syncingViews || position !in gestureActionIds.indices) return
                    val actionId = gestureActionIds[position]
                    markCustomPresetAndApply { editor ->
                        editor.putString(prefKey, actionId)
                    }
                }
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
        }
        bindGestureSpinner(spinnerGestureDoubleTap, FloatingVolumeService.KEY_GESTURE_DOUBLE_TAP)
        bindGestureSpinner(spinnerGestureTripleTap, FloatingVolumeService.KEY_GESTURE_TRIPLE_TAP)
        bindGestureSpinner(spinnerGestureInwardFlick, FloatingVolumeService.KEY_GESTURE_INWARD_FLICK)
        bindGestureSpinner(spinnerGestureLockedLongPress, FloatingVolumeService.KEY_GESTURE_LOCKED_LONG_PRESS)
        bindGestureSpinner(spinnerGestureSwipeUpDiagonal, FloatingVolumeService.KEY_GESTURE_SWIPE_UP_DIAGONAL)
        bindGestureSpinner(spinnerGestureSwipeDownDiagonal, FloatingVolumeService.KEY_GESTURE_SWIPE_DOWN_DIAGONAL)
        wireV72GestureAndWidgetViews()

        listOf(
            btnSkinAndroid14 to FloatingVolumeService.SKIN_ANDROID14,
            btnSkinIos to FloatingVolumeService.SKIN_IOS,
            btnSkinMiui to FloatingVolumeService.SKIN_MIUI,
            btnSkinOneUi to FloatingVolumeService.SKIN_ONEUI,
            btnSkinWave to FloatingVolumeService.SKIN_WAVE,
            btnSkinLiquidGlass to FloatingVolumeService.SKIN_LIQUID_GLASS,
            btnSkinNothingDot to FloatingVolumeService.SKIN_NOTHING_DOT
        ).forEach { (btn, skinId) ->
            btn.setOnClickListener {
                prefs.edit().putString(FloatingVolumeService.KEY_VOLUME_PANEL_SKIN, skinId).apply()
                updatePanelSkinSelectorUi()
            }
        }

        switchShowAllStreamsInPanel.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(FloatingVolumeService.KEY_SHOW_ALL_STREAMS, isChecked).apply()
        }

        switchSmartShotEnabled.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(LocalAiAgentController.KEY_AI_ORB_ENABLED, isChecked).apply()
            notifyServiceRefreshAppearance()
            homeDashboardController?.refresh()
            customizeTabController?.refresh()
        }

        switchOrbAutoFade.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(LocalAiAgentController.KEY_AI_ORB_AUTO_FADE, isChecked).apply()
        }

        switchAiAutoReadScreen.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(LocalAiAgentController.KEY_AUTO_READ_SCREEN, isChecked).apply()
        }

        switchAiAllowAutomation.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(LocalAiAgentController.KEY_ALLOW_AUTOMATION, isChecked).apply()
        }

        switchAiAutoSpeak.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(LocalAiAgentController.KEY_AUTO_SPEAK_SUMMARY, isChecked).apply()
        }

        listOf(
            btnSlimeFormPlayful to SlimeEvolutionManager.SlimeForm.PLAYFUL_L1,
            btnSlimeFormUtility to SlimeEvolutionManager.SlimeForm.UTILITY_L2,
            btnSlimeFormAnime to SlimeEvolutionManager.SlimeForm.ANIME_L3
        ).forEach { (btn, form) ->
            btn.setOnClickListener {
                if (slimeEvolutionManager.setActiveForm(form)) {
                    refreshSlimeEvolutionUi()
                    notifyServiceRefreshAppearance()
                    homeDashboardController?.refresh()
                    customizeTabController?.refresh()
                    customizeTabController?.playPreviewEvolutionCelebration()
                } else {
                    Toast.makeText(this, slimeEvolutionManager.getLockedHint(form), Toast.LENGTH_SHORT).show()
                }
            }
        }

        switchSlimePokeQuips.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            slimeEvolutionManager.setPokeQuipsEnabled(isChecked)
        }

        switchSlimeUnlockAll.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            slimeEvolutionManager.setUnlockAllEnabled(isChecked)
            refreshSlimeEvolutionUi()
            notifyServiceRefreshAppearance()
            homeDashboardController?.refresh()
            customizeTabController?.refresh()
            if (isChecked) {
                customizeTabController?.playPreviewEvolutionCelebration()
            }
        }

        btnToggleGoogleLensFallback.setOnClickListener {
            val showing = layoutGoogleLensFallbackBody.visibility == View.VISIBLE
            layoutGoogleLensFallbackBody.visibility = if (showing) View.GONE else View.VISIBLE
            btnToggleGoogleLensFallback.text = if (showing) {
                "Optional Web Fallback: Google Lens Session ▸"
            } else {
                "Optional Web Fallback: Google Lens Session ▾"
            }
        }

        listOf(
            btnOrbProviderLens to LocalAiAgentController.PROVIDER_GOOGLE_LENS,
            btnOrbProviderOffline to LocalAiAgentController.PROVIDER_OFFLINE_ONLY
        ).forEach { (btn, providerId) ->
            btn.setOnClickListener {
                prefs.edit().putString(LocalAiAgentController.KEY_SEARCH_PROVIDER, providerId).apply()
                updateOrbProviderButtonsUi()
            }
        }

        btnAiGoogleSignIn.setOnClickListener {
            showGoogleSignInHelperDialog()
        }

        btnAiGoogleClearSession.setOnClickListener {
            FerriteDialogCompat.showDialog(
                context = this,
                title = "Clear Google Session?",
                message = "Remove saved Google Lens / AI Mode session cookies from the built-in browser?",
                positiveText = "Clear Session",
                positiveDestructive = true,
                onPositive = {
                    GoogleLensSearchClient.clearGoogleSessionCookies {
                        runOnUiThread {
                            refreshGoogleSessionStatusUi()
                            Toast.makeText(this, "Cleared saved Google session cookies", Toast.LENGTH_SHORT).show()
                        }
                    }
                },
                negativeText = "Cancel",
                isDark = isDarkModeActive()
            )
        }

        btnOpenModelsFromOrb.setOnClickListener {
            selectSlide(2)
        }

        switchShotMagnifier.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(SmartScreenshotController.KEY_MAGNIFIER_ENABLED, isChecked).apply()
        }

        bindPrecisionSlider(seekBarOrbSize, R.id.btnMinusOrbSize, R.id.btnPlusOrbSize) { progress, commit ->
            val dpVal = 40 + progress
            tvOrbSizeValue.text = "${dpVal}dp"
            if (commit) {
                prefs.edit().putInt(LocalAiAgentController.KEY_AI_ORB_SIZE_DP, dpVal).apply()
            }
        }

        bindPrecisionSlider(seekBarOrbOpacity, R.id.btnMinusOrbOpacity, R.id.btnPlusOrbOpacity) { progress, commit ->
            val pct = 25 + progress
            tvOrbOpacityValue.text = "$pct%"
            if (commit) {
                prefs.edit().putInt(LocalAiAgentController.KEY_AI_ORB_OPACITY, pct).apply()
            }
        }

        btnAgentCatOrbs.setOnClickListener {
            val targetOrb = if (AgentCompanionRegistry.isOrb(lastOrbSubSkin)) {
                lastOrbSubSkin
            } else LocalAiAgentController.SKIN_CLASSIC
            prefs.edit().putString(LocalAiAgentController.KEY_AI_ORB_SKIN, targetOrb).apply()
            updateAgentCategoryAndSkinUi()
        }

        btnAgentCatPersonality.setOnClickListener {
            prefs.edit().putString(LocalAiAgentController.KEY_AI_ORB_SKIN, LocalAiAgentController.SKIN_SLIME).apply()
            updateAgentCategoryAndSkinUi()
        }

        listOf(
            btnOrbSkinSlime to LocalAiAgentController.SKIN_SLIME,
            btnOrbSkinClassic to LocalAiAgentController.SKIN_CLASSIC,
            btnOrbSkinCyber to LocalAiAgentController.SKIN_CYBER_RING,
            btnOrbSkinPlasma to LocalAiAgentController.SKIN_PLASMA
        ).forEach { (btn, skinId) ->
            btn.setOnClickListener {
                if (AgentCompanionRegistry.isOrb(skinId)) {
                    lastOrbSubSkin = skinId
                }
                prefs.edit().putString(LocalAiAgentController.KEY_AI_ORB_SKIN, skinId).apply()
                updateAgentCategoryAndSkinUi()
            }
        }

        listOf(
            btnOrbReactCalm to LocalAiAgentController.REACTIVITY_CALM,
            btnOrbReactBalanced to LocalAiAgentController.REACTIVITY_BALANCED,
            btnOrbReactLively to LocalAiAgentController.REACTIVITY_LIVELY
        ).forEach { (btn, reactId) ->
            btn.setOnClickListener {
                prefs.edit().putString(LocalAiAgentController.KEY_AI_ORB_REACTIVITY, reactId).apply()
                updateOrbReactivityButtonsUi()
            }
        }

        listOf(
            btnOrbFade2m to 2,
            btnOrbFade5m to 5,
            btnOrbFade10m to 10
        ).forEach { (btn, mins) ->
            btn.setOnClickListener {
                prefs.edit().putInt(LocalAiAgentController.KEY_AI_ORB_FADE_DELAY_MIN, mins).apply()
                updateOrbFadeDelayButtonsUi()
            }
        }

        listOf(
            btnOrbShrink5 to 5,
            btnOrbShrink10 to 10,
            btnOrbShrink15 to 15
        ).forEach { (btn, pct) ->
            btn.setOnClickListener {
                prefs.edit().putInt(LocalAiAgentController.KEY_AI_ORB_SHRINK_PCT, pct).apply()
                updateOrbShrinkButtonsUi()
            }
        }

        listOf(
            btnOrbTapDock to LocalAiAgentController.TAP_MODE_TOOL_DOCK,
            btnOrbTapCircle to LocalAiAgentController.TAP_MODE_CIRCLE_SEARCH,
            btnOrbTapCard to LocalAiAgentController.TAP_MODE_CHAT_CARD
        ).forEach { (btn, modeId) ->
            btn.setOnClickListener {
                prefs.edit()
                    .putString(LocalAiAgentController.KEY_AI_TAP_MODE, modeId)
                    .putBoolean(
                        LocalAiAgentController.KEY_CIRCLE_TO_SEARCH_DEFAULT,
                        modeId == LocalAiAgentController.TAP_MODE_CIRCLE_SEARCH
                    )
                    .apply()
                updateOrbTapModeButtonsUi()
            }
        }

        listOf(
            btnOrbColorModeSingle to LocalAiAgentController.COLOR_MODE_SINGLE,
            btnOrbColorModeRgb to LocalAiAgentController.COLOR_MODE_RGB
        ).forEach { (btn, modeId) ->
            btn.setOnClickListener {
                prefs.edit().putString(LocalAiAgentController.KEY_AI_ORB_COLOR_MODE, modeId).apply()
                updateOrbColorModeButtonsUi()
                updateOrbColorSwatchesUi()
            }
        }

        fun applyOrbAccentSwatch(hex: String) {
            val cleanHex = hex.uppercase()
            tvOrbColorHexValue.text = cleanHex
            prefs.edit()
                .putString(LocalAiAgentController.KEY_AI_ORB_COLOR, cleanHex)
                .putString(LocalAiAgentController.KEY_AI_ORB_COLOR_MODE, LocalAiAgentController.COLOR_MODE_SINGLE)
                .apply()
            updateOrbColorModeButtonsUi()
            updateOrbColorSwatchesUi()
        }
        btnOrbColorSky.setOnClickListener { applyOrbAccentSwatch("#38BDF8") }
        btnOrbColorViolet.setOnClickListener { applyOrbAccentSwatch("#8B5CF6") }
        btnOrbColorEmerald.setOnClickListener { applyOrbAccentSwatch("#10B981") }
        btnOrbColorRose.setOnClickListener { applyOrbAccentSwatch("#F43F5E") }
        btnOrbColorAmber.setOnClickListener { applyOrbAccentSwatch("#F59E0B") }

        switchOrbAnimAwake.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(LocalAiAgentController.KEY_AI_ORB_ANIM_AWAKE, isChecked).apply()
            notifyServiceRefreshAppearance()
            homeDashboardController?.refresh()
            customizeTabController?.refresh()
        }

        listOf(
            btnShotModeRect to SmartScreenshotController.MODE_RECT,
            btnShotModeOval to SmartScreenshotController.MODE_OVAL,
            btnShotModeLasso to SmartScreenshotController.MODE_LASSO,
            btnShotModePolygon to SmartScreenshotController.MODE_POLYGON,
            btnShotModeMulti to SmartScreenshotController.MODE_MULTI
        ).forEach { (btn, modeId) ->
            btn.setOnClickListener {
                prefs.edit().putString(SmartScreenshotController.KEY_DEFAULT_MODE, modeId).apply()
                updateSmartShotModeButtonsUi()
            }
        }

        bindPrecisionSlider(seekBarShotBorderWidth, R.id.btnMinusShotBorderWidth, R.id.btnPlusShotBorderWidth) { progress, commit ->
            tvShotBorderWidthValue.text = "${progress}dp"
            if (commit) {
                prefs.edit().putInt(SmartScreenshotController.KEY_DEFAULT_BORDER_DP, progress).apply()
            }
        }

        bindPrecisionSlider(seekBarShotCornerRadius, R.id.btnMinusShotCornerRadius, R.id.btnPlusShotCornerRadius) { progress, commit ->
            tvShotCornerRadiusValue.text = "${progress}dp"
            if (commit) {
                prefs.edit().putInt(SmartScreenshotController.KEY_DEFAULT_CORNER_RADIUS_DP, progress).apply()
            }
        }

        switchShotSolidBg.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            val fmt = if (isChecked) SmartScreenshotController.FORMAT_PNG_SOLID else SmartScreenshotController.FORMAT_PNG_TRANSPARENT
            prefs.edit().putString(SmartScreenshotController.KEY_SAVE_FORMAT, fmt).apply()
        }

        switchShotKeepProjectionAlive.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(SmartScreenshotController.KEY_KEEP_PROJECTION_ALIVE, isChecked).apply()
            refreshSmartShotSessionStatusUi()
        }

        listOf(
            btnShotTimeout5 to 5,
            btnShotTimeout10 to 10,
            btnShotTimeout15 to 15,
            btnShotTimeout30 to 30
        ).forEach { (btn, mins) ->
            btn.setOnClickListener {
                prefs.edit().putInt(SmartScreenshotController.KEY_PROJECTION_TIMEOUT_MIN, mins).apply()
                updateShotTimeoutButtonsUi()
                refreshSmartShotSessionStatusUi()
            }
        }

        btnStopCaptureSession.setOnClickListener {
            val stopIntent = Intent(this, FloatingVolumeService::class.java).apply {
                action = FloatingVolumeService.ACTION_STOP_CAPTURE_SESSION
            }
            try {
                ContextCompat.startForegroundService(this, stopIntent)
            } catch (_: Exception) {
                prefs.edit().putLong(SmartScreenshotController.KEY_PROJECTION_ACTIVE_UNTIL_MS, 0L).apply()
            }
            refreshSmartShotSessionStatusUi()
        }

        switchExtraDim.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            ExtraDimActions.setEnabled(this, isChecked)
        }

        bindPrecisionSlider(seekBarExtraDimOpacity, R.id.btnMinusExtraDimOpacity, R.id.btnPlusExtraDimOpacity) { progress, commit ->
            val pct = 5 + progress
            tvExtraDimOpacityValue.text = "$pct%"
            if (commit) {
                prefs.edit().putInt(FloatingVolumeService.KEY_EXTRA_DIM_OPACITY_PCT, pct).apply()
            }
        }

        bindPrecisionSlider(seekBarExtraDimWarmth, R.id.btnMinusExtraDimWarmth, R.id.btnPlusExtraDimWarmth) { progress, commit ->
            tvExtraDimWarmthValue.text = "$progress%"
            if (commit) {
                prefs.edit().putInt(FloatingVolumeService.KEY_EXTRA_DIM_WARMTH_PCT, progress).apply()
            }
        }

        switchEqEnabled.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(FloatingVolumeService.KEY_EQ_ENABLED, isChecked).apply()
            updateEqSummaryUi()
            refreshDrillDownScents()
        }

        bindPrecisionSlider(seekBarEqBassBoost, R.id.btnMinusEqBassBoost, R.id.btnPlusEqBassBoost) { progress, commit ->
            tvEqBassValue.text = "$progress%"
            if (commit) {
                prefs.edit().putInt(FloatingVolumeService.KEY_EQ_BASS_BOOST_PCT, progress).apply()
                updateEqSummaryUi()
                refreshDrillDownScents()
            }
        }

        switchClipboardVaultEnabled.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(FloatingVolumeService.KEY_CLIPBOARD_VAULT_ENABLED, isChecked).apply()
        }

        switchEdgeGestures.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(FloatingVolumeService.KEY_EDGE_GESTURES_ENABLED, isChecked).apply()
        }

        switchAssistiveMenu.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(FloatingVolumeService.KEY_ASSISTIVE_MENU_ENABLED, isChecked).apply()
        }

        btnConfigureAssistiveActions.setOnClickListener {
            showConfigureAssistiveActionsDialog()
        }

        listOf(
            btnSleep15 to 15,
            btnSleep30 to 30,
            btnSleep45 to 45,
            btnSleep60 to 60
        ).forEach { (btn, mins) ->
            btn.setOnClickListener {
                prefs.edit().putInt(FloatingVolumeService.KEY_SLEEP_TIMER_MINUTES, mins).apply()
                updateSleepDurationButtonsUi()
            }
        }

        switchSleepTimerFade.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(FloatingVolumeService.KEY_SLEEP_TIMER_FADE_AUDIO, isChecked).apply()
        }

        switchQuietHours.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(FloatingVolumeService.KEY_QUIET_HOURS_ENABLED, isChecked).apply()
        }

        fun openTimePicker(prefKey: String, labelPrefix: String, btn: Button, defaultHhMm: String) {
            val parts = (prefs.getString(prefKey, defaultHhMm) ?: defaultHhMm).split(":")
            val hour = parts.getOrNull(0)?.toIntOrNull() ?: 22
            val minVal = parts.getOrNull(1)?.toIntOrNull() ?: 0
            TimePickerDialog(this, { _, h, m ->
                val formatted = String.format(java.util.Locale.ROOT, "%02d:%02d", h, m)
                prefs.edit().putString(prefKey, formatted).apply()
                btn.text = "$labelPrefix: $formatted"
            }, hour, minVal, true).show()
        }
        btnQuietStartTime.setOnClickListener {
            openTimePicker(FloatingVolumeService.KEY_QUIET_START, "Start", btnQuietStartTime, "22:30")
        }
        btnQuietEndTime.setOnClickListener {
            openTimePicker(FloatingVolumeService.KEY_QUIET_END, "End", btnQuietEndTime, "07:00")
        }
        spinnerQuietPreset.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (syncingViews || position !in presetIdsCache.indices) return
                prefs.edit().putString(FloatingVolumeService.KEY_QUIET_PRESET_ID, presetIdsCache[position]).apply()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        switchDndSync.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(FloatingVolumeService.KEY_DND_SYNC_ENABLED, isChecked).apply()
        }

        spinnerDndPreset.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (syncingViews || position !in presetIdsCache.indices) return
                prefs.edit().putString(FloatingVolumeService.KEY_DND_PRESET_ID, presetIdsCache[position]).apply()
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        switchPerAppRules.setOnCheckedChangeListener { _, isChecked ->
            if (syncingViews) return@setOnCheckedChangeListener
            prefs.edit().putBoolean(FloatingVolumeService.KEY_PER_APP_RULES_ENABLED, isChecked).apply()
            if (isChecked && !isUsageAccessGranted()) {
                Toast.makeText(this, "Grant Usage Access on Permissions tab for per-app detection", Toast.LENGTH_LONG).show()
                openMorePermissions()
            }
        }
        btnAddPerAppRule.setOnClickListener {
            showAddPerAppRuleDialog()
        }

        btnStartService.setOnClickListener {
            if (FloatingVolumeService.isInstanceRunning) {
                return@setOnClickListener
            }
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(
                    this,
                    "Cannot start floating service: Display Over Other Apps permission is off. Enable it in the Permissions screen opening now.",
                    Toast.LENGTH_LONG
                ).show()
                openMorePermissions()
                requestOverlayPermissionIfNeeded()
                return@setOnClickListener
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                launchFloatingService()
            }
        }

        btnStopService.setOnClickListener {
            prefs.edit().putBoolean(FloatingVolumeService.KEY_USER_WANTED_SERVICE_RUNNING, false).apply()
            stopService(Intent(this, FloatingVolumeService::class.java))
            updateServiceButtonsUi()
            homeDashboardController?.refresh()
            FloatingVolumeWidgetProvider.requestRefresh(this)
            FloatingSleepTimerWidgetProvider.requestRefresh(this)
        }

        bindPrecisionSlider(seekBarWidth, R.id.btnMinusWidth, R.id.btnPlusWidth) { progress, commit ->
            val widthDp = MIN_WIDTH_DP + progress
            tvWidthValue.text = "$widthDp dp"
            if (commit) {
                markCustomPresetAndApply { it.putInt(FloatingVolumeService.KEY_WIDTH_DP, widthDp) }
            }
        }

        bindPrecisionSlider(seekBarHeight, R.id.btnMinusHeight, R.id.btnPlusHeight) { progress, commit ->
            val heightDp = MIN_HEIGHT_DP + progress
            tvHeightValue.text = "$heightDp dp"
            if (commit) {
                markCustomPresetAndApply { it.putInt(FloatingVolumeService.KEY_HEIGHT_DP, heightDp) }
            }
        }

        bindPrecisionSlider(seekBarTransparency, R.id.btnMinusTransparency, R.id.btnPlusTransparency) { progress, commit ->
            val alphaPct = MIN_ALPHA_PCT + progress
            tvTransparencyValue.text = "$alphaPct%"
            if (commit) {
                markCustomPresetAndApply { it.putInt(FloatingVolumeService.KEY_TRANSPARENCY_PCT, alphaPct) }
            }
        }

        listOf(
            btnTapStepVolume to false,
            btnTapOpenPanel to true
        ).forEach { (btn, opensPanel) ->
            btn.setOnClickListener {
                val mode = if (opensPanel) FloatingVolumeService.SINGLE_TAP_OPEN_PANEL else FloatingVolumeService.SINGLE_TAP_STEP
                syncingViews = true
                switchSingleTapSlider.isChecked = opensPanel
                syncingViews = false
                markCustomPresetAndApply { it.putString(FloatingVolumeService.KEY_SINGLE_TAP_BEHAVIOR, mode) }
                updateSingleTapButtonsUi()
                updatePresetPriorityStatusRow()
            }
        }

        listOf(
            btnIconArrows to FloatingVolumeService.ICON_STYLE_ARROWS,
            btnIconSpeaker to FloatingVolumeService.ICON_STYLE_SPEAKER,
            btnIconBars to FloatingVolumeService.ICON_STYLE_BARS,
            btnIconDot to FloatingVolumeService.ICON_STYLE_DOT,
            btnIconNone to FloatingVolumeService.ICON_STYLE_NONE
        ).forEach { (btn, iconStyle) ->
            btn.setOnClickListener {
                markCustomPresetAndApply { it.putString(FloatingVolumeService.KEY_HANDLE_ICON_STYLE, iconStyle) }
                updateHandleIconStyleButtonsUi()
                updatePresetPriorityStatusRow()
            }
        }

        val presetColors = mapOf(
            R.id.btnColorBlue to Color.parseColor("#2563EB"),
            R.id.btnColorEmerald to Color.parseColor("#10B981"),
            R.id.btnColorAmber to Color.parseColor("#F59E0B"),
            R.id.btnColorRose to Color.parseColor("#E11D48"),
            R.id.btnColorCyan to Color.parseColor("#06B6D4"),
            R.id.btnColorWhite to Color.parseColor("#F8FAFC")
        )
        presetColors.forEach { (viewId, colorInt) ->
            findViewById<Button>(viewId).setOnClickListener {
                saveOverlayColor(colorInt)
                applyColorToPickerViews(colorInt)
            }
        }

        fun applyRgbChannels(commit: Boolean) {
            val r = seekBarRed.progress
            val g = seekBarGreen.progress
            val b = seekBarBlue.progress
            tvRedValue.text = "$r"
            tvGreenValue.text = "$g"
            tvBlueValue.text = "$b"
            if (updatingColorSliders || !commit) return
            val colorInt = Color.rgb(r, g, b)
            saveOverlayColor(colorInt)
            viewColorPreview.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(6f)
                setColor(colorInt)
                setStroke(dpI(1), Color.parseColor(if (isDarkModeActive()) "#334155" else "#CBD5E1"))
            }
            tvColorHex.text = String.format(java.util.Locale.ROOT, "#%06X", 0xFFFFFF and colorInt)
            updateHandleColorSwatchesUi(colorInt)
            updateOrientationPreviewBox()
        }
        bindPrecisionSlider(seekBarRed, R.id.btnMinusRed, R.id.btnPlusRed, step = 4) { _, commit -> applyRgbChannels(commit) }
        bindPrecisionSlider(seekBarGreen, R.id.btnMinusGreen, R.id.btnPlusGreen, step = 4) { _, commit -> applyRgbChannels(commit) }
        bindPrecisionSlider(seekBarBlue, R.id.btnMinusBlue, R.id.btnPlusBlue, step = 4) { _, commit -> applyRgbChannels(commit) }

        btnTargetPortrait.setOnClickListener {
            orientTargetLandscape = false
            updateOrientTargetButtonsUi()
            syncPositionSlidersForSelectedTarget()
        }
        btnTargetLandscape.setOnClickListener {
            orientTargetLandscape = true
            updateOrientTargetButtonsUi()
            syncPositionSlidersForSelectedTarget()
        }

        fun saveDockedSideAndY() {
            val isLandscapeTarget = orientTargetLandscape
            val (maxX, maxY) = getMaxBoundsForOrientation(isLandscapeTarget)
            val (safeMinX, safeMaxX) = getSafeXRangeForOrientation(isLandscapeTarget, maxX)
            val (safeMinY, safeMaxY) = getSafeYRangeForOrientation(isLandscapeTarget, maxY)
            val isLeft = dockedSideLeft
            val pxX = if (isLeft) safeMinX else safeMaxX
            val yPct = seekBarPosY.progress
            val pxY = (((yPct / 100f) * (safeMaxY - safeMinY)) + safeMinY).toInt().coerceIn(safeMinY, safeMaxY)

            updatingPositionSliders = true
            prefs.edit().apply {
                if (isLandscapeTarget) {
                    putInt(FloatingVolumeService.KEY_POS_X_LANDSCAPE, pxX)
                    putInt(FloatingVolumeService.KEY_POS_Y_LANDSCAPE, pxY)
                } else {
                    putInt(FloatingVolumeService.KEY_POS_X_PORTRAIT, pxX)
                    putInt(FloatingVolumeService.KEY_POS_Y_PORTRAIT, pxY)
                }
                apply()
            }
            updatingPositionSliders = false
            updatePositionLabels(isLandscapeTarget, isLeft, pxY, yPct)
            refreshSavedPositionsText()
            updateOrientationPreviewBox()
        }

        btnSideLeft.setOnClickListener {
            dockedSideLeft = true
            updateDockedSideButtonsUi()
            saveDockedSideAndY()
        }
        btnSideRight.setOnClickListener {
            dockedSideLeft = false
            updateDockedSideButtonsUi()
            saveDockedSideAndY()
        }

        bindPrecisionSlider(seekBarPosY, R.id.btnMinusPosY, R.id.btnPlusPosY, step = 2) { _, commit ->
            if (updatingPositionSliders || !commit) return@bindPrecisionSlider
            saveDockedSideAndY()
        }
    }

    private fun showBackupExportOptionsDialog() {
        val dark = isDarkModeActive()
        val dialog = Dialog(this).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            if (appLockManager?.shouldUseFlagSecure() == true) {
                window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
        val cardBg = Color.parseColor(if (dark) "#0E0E12" else "#FFFFFF")
        val insetBg = Color.parseColor(if (dark) "#16161D" else "#F1F5F9")
        val stroke = Color.parseColor(if (dark) "#1E1E26" else "#CBD5E1")
        val textPri = Color.parseColor(if (dark) "#F2F2F5" else "#0F172A")
        val textMut = Color.parseColor(if (dark) "#9CA3AF" else "#475569")
        val accent = Color.parseColor(if (dark) "#06B6D4" else "#0284C7")

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpI(18), dpI(18), dpI(18), dpI(16))
            background = GradientDrawable().apply {
                cornerRadius = dpF(18f)
                setColor(cardBg)
                setStroke(dpI(1), stroke)
            }
        }
        root.addView(TextView(this).apply {
            text = "Export Backup"
            setTextColor(textPri)
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
        })
        root.addView(TextView(this).apply {
            text = "Choose sections to include & optional AES-256-GCM passphrase encryption (.ferritebak):"
            setTextColor(textMut)
            textSize = 12f
            setPadding(0, dpI(4), 0, dpI(10))
        })

        val selectedSections = EncryptedBackupCodec.BackupSection.values().toMutableSet()
        EncryptedBackupCodec.BackupSection.values().forEach { sec ->
            val cb = CheckBox(this).apply {
                text = sec.label
                isChecked = true
                minHeight = dpI(44)
                setTextColor(textPri)
                textSize = 12.5f
                setOnCheckedChangeListener { _, checked ->
                    if (checked) selectedSections.add(sec) else selectedSections.remove(sec)
                }
            }
            root.addView(cb)
        }

        val etPass = EditText(this).apply {
            hint = "Optional passphrase (min 4 chars for .ferritebak)"
            setTextColor(textPri)
            setHintTextColor(textMut)
            textSize = 13f
            minHeight = dpI(48)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setPadding(dpI(12), dpI(8), dpI(12), dpI(8))
            background = GradientDrawable().apply {
                cornerRadius = dpF(10f)
                setColor(insetBg)
                setStroke(dpI(1), stroke)
            }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dpI(8)
                bottomMargin = dpI(12)
            }
        }
        root.addView(etPass)

        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnJson = TextView(this).apply {
            text = "Export .json"
            gravity = Gravity.CENTER
            minHeight = dpI(48)
            setTextColor(textPri)
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            background = GradientDrawable().apply {
                cornerRadius = dpF(12f)
                setColor(insetBg)
                setStroke(dpI(1), stroke)
            }
            setOnClickListener {
                pendingExportSections = if (selectedSections.isEmpty()) EncryptedBackupCodec.BackupSection.values().toSet() else selectedSections.toSet()
                pendingExportPassphrase = null
                dialog.dismiss()
                exportBackupLauncher.launch("floating-volume-backup.json")
            }
        }
        val btnEnc = TextView(this).apply {
            text = "Encrypt .ferritebak"
            gravity = Gravity.CENTER
            minHeight = dpI(48)
            setTextColor(Color.WHITE)
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            background = GradientDrawable().apply {
                cornerRadius = dpF(12f)
                setColor(accent)
            }
            setOnClickListener {
                val pass = etPass.text?.toString()?.trim().orEmpty()
                if (pass.length < 4) {
                    etPass.error = "Enter at least 4 characters"
                    return@setOnClickListener
                }
                pendingExportSections = if (selectedSections.isEmpty()) EncryptedBackupCodec.BackupSection.values().toSet() else selectedSections.toSet()
                pendingExportPassphrase = pass
                dialog.dismiss()
                exportBackupLauncher.launch("ferrite-backup.ferritebak")
            }
        }
        btnRow.addView(btnJson, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dpI(8) })
        btnRow.addView(btnEnc, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f))
        root.addView(btnRow)
        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout((resources.displayMetrics.widthPixels * 0.92f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        activeBackupDialogs.add(dialog)
        dialog.setOnDismissListener { activeBackupDialogs.remove(dialog) }
        runCatching { dialog.show() }.onFailure { activeBackupDialogs.remove(dialog) }
    }

    private fun writeBackupToUri(uri: Uri) {
        val pass = pendingExportPassphrase
        val sections = pendingExportSections
        pendingExportPassphrase = null
        pendingExportSections = EncryptedBackupCodec.BackupSection.values().toSet()
        try {
            val root = SettingsBackupManager.buildBackupJson(
                context = this,
                prefs = prefs,
                maxPortraitBounds = getMaxBoundsForOrientation(false),
                maxLandscapeBounds = getMaxBoundsForOrientation(true),
                perAppRules = getSavedPerAppRulesArray(),
                btDeviceRules = getSavedBtDeviceRulesArray(),
                presets = getSavedPresetsArray(),
                assistiveActions = getAssistiveActionsList(),
                activePresetKey = KEY_ACTIVE_PRESET_ID
            )
            val filtered = EncryptedBackupCodec.filterSectionsJson(root.toString(2), sections)
            val payloadOut = if (!pass.isNullOrBlank()) {
                EncryptedBackupCodec.encryptJsonPayload(filtered, pass)
            } else {
                filtered
            }
            contentResolver.openOutputStream(uri)?.use { stream ->
                stream.write(payloadOut.toByteArray(Charsets.UTF_8))
            }
            FerriteBannerHost.show(
                this,
                if (!pass.isNullOrBlank()) "Encrypted .ferritebak exported" else "Backup exported successfully",
                tone = FerriteBannerHost.Tone.SUCCESS,
                isDark = isDarkModeActive()
            )
        } catch (e: Exception) {
            FerriteBannerHost.show(
                this,
                "Backup export failed (${e.message ?: "storage access error"})",
                tone = FerriteBannerHost.Tone.ERROR,
                isDark = isDarkModeActive()
            )
        }
    }

    private fun readBackupFromUri(uri: Uri) {
        backupIoExecutor.execute {
            val validation = SettingsBackupManager.readAndValidateBackupUri(
                context = this,
                prefs = prefs,
                uri = uri,
                gestureActionIds = gestureActionIds,
                smartShotModeIds = smartShotModeIds,
                aiOrbSkinIds = aiOrbSkinIds,
                aiOrbColorModeIds = aiOrbColorModeIds,
                aiOrbReactivityIds = aiOrbReactivityIds,
                aiOrbTapModeIds = aiOrbTapModeIds
            )
            uiHandler.post {
                if (isFinishing || isDestroyed) return@post
                handleBackupValidationResult(validation)
            }
        }
    }

    private fun handleBackupValidationResult(validation: SettingsBackupManager.BackupValidationResult) {
        when (validation) {
            is SettingsBackupManager.BackupValidationResult.Invalid -> {
                FerriteBannerHost.show(this, validation.errorMessage, tone = FerriteBannerHost.Tone.ERROR, isDark = isDarkModeActive())
            }
            is SettingsBackupManager.BackupValidationResult.Encrypted -> {
                promptDecryptBackupPassphrase(validation.envelopeText, validation.fileSizeBytes)
            }
            is SettingsBackupManager.BackupValidationResult.Valid -> {
                val preview = validation.preview
                val dialog = SettingsBackupManager.buildRestorePreviewDialog(
                    activity = this,
                    preview = preview,
                    isDark = isDarkModeActive()
                ) {
                    applyValidatedBackupRestore(preview.rawJsonText)
                }
                val moreCtrl = moreTabController
                if (moreCtrl != null) {
                    moreCtrl.showTrackedDialog(dialog)
                } else {
                    activeBackupDialogs.add(dialog)
                    dialog.setOnDismissListener { activeBackupDialogs.remove(dialog) }
                    runCatching { dialog.show() }.onFailure { activeBackupDialogs.remove(dialog) }
                }
            }
        }
    }

    private fun promptDecryptBackupPassphrase(envelopeText: String, fileSizeBytes: Long) {
        val dark = isDarkModeActive()
        val dialog = Dialog(this).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        val cardBg = Color.parseColor(if (dark) "#0E0E12" else "#FFFFFF")
        val insetBg = Color.parseColor(if (dark) "#16161D" else "#F1F5F9")
        val stroke = Color.parseColor(if (dark) "#1E1E26" else "#CBD5E1")
        val textPri = Color.parseColor(if (dark) "#F2F2F5" else "#0F172A")
        val accent = Color.parseColor(if (dark) "#06B6D4" else "#0284C7")
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpI(18), dpI(18), dpI(18), dpI(16))
            background = GradientDrawable().apply {
                cornerRadius = dpF(18f)
                setColor(cardBg)
                setStroke(dpI(1), stroke)
            }
        }
        root.addView(TextView(this).apply {
            text = "Decrypt .ferritebak Backup"
            setTextColor(textPri)
            textSize = 16.5f
            setTypeface(null, Typeface.BOLD)
        })
        val etPass = EditText(this).apply {
            hint = "Enter backup passphrase"
            setTextColor(textPri)
            setHintTextColor(Color.parseColor(if (dark) "#9CA3AF" else "#64748B"))
            minHeight = dpI(48)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setPadding(dpI(12), dpI(8), dpI(12), dpI(8))
            background = GradientDrawable().apply {
                cornerRadius = dpF(10f)
                setColor(insetBg)
                setStroke(dpI(1), stroke)
            }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dpI(10)
                bottomMargin = dpI(12)
            }
        }
        root.addView(etPass)
        val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnCancel = TextView(this).apply {
            text = "Cancel"
            gravity = Gravity.CENTER
            minHeight = dpI(48)
            setTextColor(textPri)
            setTypeface(null, Typeface.BOLD)
            background = GradientDrawable().apply {
                cornerRadius = dpF(12f)
                setColor(insetBg)
                setStroke(dpI(1), stroke)
            }
            setOnClickListener { dialog.dismiss() }
        }
        val btnDecrypt = TextView(this).apply {
            text = "Decrypt & Preview"
            gravity = Gravity.CENTER
            minHeight = dpI(48)
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            background = GradientDrawable().apply {
                cornerRadius = dpF(12f)
                setColor(accent)
            }
            setOnClickListener {
                val pass = etPass.text?.toString().orEmpty()
                if (pass.isEmpty()) {
                    etPass.error = "Passphrase required"
                    return@setOnClickListener
                }
                dialog.dismiss()
                backupIoExecutor.execute {
                    val result = runCatching {
                        val plain = EncryptedBackupCodec.decryptJsonPayload(envelopeText, pass)
                        SettingsBackupManager.validateBackupJsonText(
                            prefs = prefs,
                            jsonText = plain,
                            fileSizeBytes = fileSizeBytes,
                            gestureActionIds = gestureActionIds,
                            smartShotModeIds = smartShotModeIds,
                            aiOrbSkinIds = aiOrbSkinIds,
                            aiOrbColorModeIds = aiOrbColorModeIds,
                            aiOrbReactivityIds = aiOrbReactivityIds,
                            aiOrbTapModeIds = aiOrbTapModeIds
                        )
                    }.getOrElse { err ->
                        SettingsBackupManager.BackupValidationResult.Invalid(
                            "Decryption failed: ${err.message ?: "incorrect passphrase"}"
                        )
                    }
                    uiHandler.post {
                        if (!isFinishing && !isDestroyed) {
                            handleBackupValidationResult(result)
                        }
                    }
                }
            }
        }
        btnRow.addView(btnCancel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dpI(8) })
        btnRow.addView(btnDecrypt, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f))
        root.addView(btnRow)
        dialog.setContentView(root)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout((resources.displayMetrics.widthPixels * 0.9f).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        activeBackupDialogs.add(dialog)
        dialog.setOnDismissListener { activeBackupDialogs.remove(dialog) }
        runCatching { dialog.show() }.onFailure { activeBackupDialogs.remove(dialog) }
    }

    private fun applyValidatedBackupRestore(rawJsonText: String) {
        try {
            val result = SettingsBackupManager.restoreBackupJson(
                prefs = prefs,
                jsonText = rawJsonText,
                gestureActionIds = gestureActionIds,
                smartShotModeIds = smartShotModeIds,
                aiOrbSkinIds = aiOrbSkinIds,
                aiOrbColorModeIds = aiOrbColorModeIds,
                aiOrbReactivityIds = aiOrbReactivityIds,
                aiOrbTapModeIds = aiOrbTapModeIds,
                assistiveCatalogIds = assistiveCatalogIds,
                activePresetKey = KEY_ACTIVE_PRESET_ID
            )

            ensurePresetsExist()
            snapAllOrientationsToEdgeIfNeeded()

            if (result.newDarkTheme != result.prevDarkTheme) {
                applyThemeAwareButtonSkins(forceSkin = true)
                notifyServiceRefreshAppearance()
            }

            performFullSettingsResync()
            ExtraDimActions.refreshAllSurfaces(this)
            SleepTimerActions.refreshAllSurfaces(this)
            Toast.makeText(
                this,
                "Backup restored (${result.appliedKeyCount} settings). Undo snapshot saved.",
                Toast.LENGTH_SHORT
            ).show()
        } catch (e: Exception) {
            Toast.makeText(
                this,
                "Restore aborted (${e.message ?: "invalid backup"}). Check the JSON file and try again.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun refreshBackupRollbackUi() {
        if (!::btnUndoBackupRestore.isInitialized || !::tvBackupRollbackStatus.isInitialized) return
        val label = SettingsBackupManager.getUndoRestoreLabel(prefs)
        if (label != null) {
            tvBackupRollbackStatus.text = "Rollback ready: $label"
            tvBackupRollbackStatus.visibility = View.VISIBLE
            btnUndoBackupRestore.visibility = View.VISIBLE
        } else {
            tvBackupRollbackStatus.visibility = View.GONE
            btnUndoBackupRestore.visibility = View.GONE
        }
    }

    private fun undoLastBackupRestore() {
        val result = SettingsBackupManager.restorePreImportRollback(
            prefs = prefs,
            gestureActionIds = gestureActionIds,
            smartShotModeIds = smartShotModeIds,
            aiOrbSkinIds = aiOrbSkinIds,
            aiOrbColorModeIds = aiOrbColorModeIds,
            aiOrbReactivityIds = aiOrbReactivityIds,
            aiOrbTapModeIds = aiOrbTapModeIds,
            assistiveCatalogIds = assistiveCatalogIds,
            activePresetKey = KEY_ACTIVE_PRESET_ID
        )
        if (result == null) {
            Toast.makeText(
                this,
                "No rollback snapshot available because no backup restore has run yet.",
                Toast.LENGTH_SHORT
            ).show()
            refreshBackupRollbackUi()
            return
        }
        ensurePresetsExist()
        snapAllOrientationsToEdgeIfNeeded()
        if (result.newDarkTheme != result.prevDarkTheme) {
            applyThemeAwareButtonSkins(forceSkin = true)
            notifyServiceRefreshAppearance()
        }
        ExtraDimActions.refreshAllSurfaces(this)
        SleepTimerActions.refreshAllSurfaces(this)
        performFullSettingsResync()
        Toast.makeText(this, "Reverted to pre-restore snapshot", Toast.LENGTH_SHORT).show()
    }

    private fun saveOverlayColor(colorInt: Int) {
        markCustomPresetAndApply { it.putInt(FloatingVolumeService.KEY_OVERLAY_COLOR, colorInt) }
        updateOrientationPreviewBox()
    }

    private fun applyColorToPickerViews(colorInt: Int) {
        updatingColorSliders = true
        val r = Color.red(colorInt)
        val g = Color.green(colorInt)
        val b = Color.blue(colorInt)
        seekBarRed.progress = r
        seekBarGreen.progress = g
        seekBarBlue.progress = b
        if (::tvRedValue.isInitialized) tvRedValue.text = "$r"
        if (::tvGreenValue.isInitialized) tvGreenValue.text = "$g"
        if (::tvBlueValue.isInitialized) tvBlueValue.text = "$b"
        viewColorPreview.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(6f)
            setColor(colorInt)
            setStroke(dpI(1), Color.parseColor(if (isDarkModeActive()) "#334155" else "#CBD5E1"))
        }
        tvColorHex.text = String.format(java.util.Locale.ROOT, "#%06X", 0xFFFFFF and colorInt)
        updateHandleColorSwatchesUi(colorInt)
        updatingColorSliders = false
        updateOrientationPreviewBox()
    }

    private fun getMaxBoundsForOrientation(isLandscape: Boolean): Pair<Int, Int> {
        val metrics = resources.displayMetrics
        val shortSide = min(metrics.widthPixels, metrics.heightPixels)
        val longSide = max(metrics.widthPixels, metrics.heightPixels)
        val screenW = if (isLandscape) longSide else shortSide
        val screenH = if (isLandscape) shortSide else longSide
        val widthDp = prefs.getInt(
            FloatingVolumeService.KEY_WIDTH_DP,
            FloatingVolumeService.DEFAULT_WIDTH_DP
        )
        val heightDp = prefs.getInt(
            FloatingVolumeService.KEY_HEIGHT_DP,
            FloatingVolumeService.DEFAULT_HEIGHT_DP
        )
        val displayMode = prefs.getString(
            FloatingVolumeService.KEY_DISPLAY_MODE,
            FloatingVolumeService.DEFAULT_DISPLAY_MODE
        ) ?: FloatingVolumeService.DISPLAY_MINIMAL
        val alphaPct = prefs.getInt(
            FloatingVolumeService.KEY_TRANSPARENCY_PCT,
            FloatingVolumeService.DEFAULT_TRANSPARENCY_PCT
        )
        val hasSideBadge = displayMode == FloatingVolumeService.DISPLAY_PERCENT_BADGE &&
            alphaPct > 0 && !(widthDp >= 44 && heightDp >= 32)
        val sideBadgePx = if (hasSideBadge) (48 * metrics.density).toInt() else 0
        val wPx = (widthDp * metrics.density).toInt().coerceAtLeast(1) + sideBadgePx
        val hPx = (heightDp * metrics.density).toInt().coerceAtLeast(1)
        return (screenW - wPx).coerceAtLeast(1) to (screenH - hPx).coerceAtLeast(1)
    }

    private fun getSafeXRangeForOrientation(isLandscape: Boolean, maxX: Int): Pair<Int, Int> {
        if (!prefs.getBoolean(FloatingVolumeService.KEY_AVOID_SAFE_ZONES, FloatingVolumeService.DEFAULT_AVOID_SAFE_ZONES)) {
            return 0 to maxX
        }
        val currentlyLand = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        if (isLandscape != currentlyLand) return 0 to maxX
        val minX = safeInsetLeft.coerceIn(0, maxX)
        val safeMaxX = (maxX - safeInsetRight).coerceIn(minX, maxX)
        return minX to safeMaxX
    }

    private fun getSafeYRangeForOrientation(isLandscape: Boolean, maxY: Int): Pair<Int, Int> {
        if (!prefs.getBoolean(FloatingVolumeService.KEY_AVOID_SAFE_ZONES, FloatingVolumeService.DEFAULT_AVOID_SAFE_ZONES)) {
            return 0 to maxY
        }
        val currentlyLand = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        if (isLandscape != currentlyLand) return 0 to maxY
        val minY = safeInsetTop.coerceIn(0, maxY)
        val safeMaxY = (maxY - safeInsetBottom).coerceIn(minY, maxY)
        return minY to safeMaxY
    }

    private fun getMaxBrightnessBoundsForOrientation(isLandscape: Boolean): Pair<Int, Int> {
        val metrics = resources.displayMetrics
        val shortSide = min(metrics.widthPixels, metrics.heightPixels)
        val longSide = max(metrics.widthPixels, metrics.heightPixels)
        val screenW = if (isLandscape) longSide else shortSide
        val screenH = if (isLandscape) shortSide else longSide
        val bwDp = prefs.getInt(
            FloatingVolumeService.KEY_BRIGHTNESS_WIDTH_DP,
            FloatingVolumeService.DEFAULT_BRIGHTNESS_WIDTH_DP
        ).coerceIn(12, 40)
        val bhDp = prefs.getInt(
            FloatingVolumeService.KEY_BRIGHTNESS_HEIGHT_DP,
            FloatingVolumeService.DEFAULT_BRIGHTNESS_HEIGHT_DP
        ).coerceIn(48, 160)
        val wPx = (bwDp * metrics.density).toInt().coerceAtLeast(1)
        val hPx = (bhDp * metrics.density).toInt().coerceAtLeast(1)
        return (screenW - wPx).coerceAtLeast(1) to (screenH - hPx).coerceAtLeast(1)
    }

    private fun snapAllOrientationsToEdgeIfNeeded() {
        val (maxPX, _) = getMaxBoundsForOrientation(false)
        val (maxLX, _) = getMaxBoundsForOrientation(true)
        val (minPX, safeMaxPX) = getSafeXRangeForOrientation(false, maxPX)
        val (minLX, safeMaxLX) = getSafeXRangeForOrientation(true, maxLX)
        val pX = prefs.getInt(FloatingVolumeService.KEY_POS_X_PORTRAIT, safeMaxPX)
        val lX = prefs.getInt(FloatingVolumeService.KEY_POS_X_LANDSCAPE, minLX)
        val dockedPX = if (pX <= (minPX + safeMaxPX) / 2) minPX else safeMaxPX
        val dockedLX = if (lX <= (minLX + safeMaxLX) / 2) minLX else safeMaxLX

        val (maxBPX, _) = getMaxBrightnessBoundsForOrientation(false)
        val (maxBLX, _) = getMaxBrightnessBoundsForOrientation(true)
        val (minBPX, safeMaxBPX) = getSafeXRangeForOrientation(false, maxBPX)
        val (minBLX, safeMaxBLX) = getSafeXRangeForOrientation(true, maxBLX)
        val bpX = prefs.getInt(FloatingVolumeService.KEY_BRIGHTNESS_POS_X_PORTRAIT, minBPX)
        val blX = prefs.getInt(FloatingVolumeService.KEY_BRIGHTNESS_POS_X_LANDSCAPE, safeMaxBLX)
        val dockedBPX = if (bpX <= (minBPX + safeMaxBPX) / 2) minBPX else safeMaxBPX
        val dockedBLX = if (blX <= (minBLX + safeMaxBLX) / 2) minBLX else safeMaxBLX

        prefs.edit()
            .putInt(FloatingVolumeService.KEY_POS_X_PORTRAIT, dockedPX)
            .putInt(FloatingVolumeService.KEY_POS_X_LANDSCAPE, dockedLX)
            .putInt(FloatingVolumeService.KEY_BRIGHTNESS_POS_X_PORTRAIT, dockedBPX)
            .putInt(FloatingVolumeService.KEY_BRIGHTNESS_POS_X_LANDSCAPE, dockedBLX)
            .apply()
        syncPositionSlidersForSelectedTarget()
        refreshSavedPositionsText()
    }

    private fun syncPositionSlidersForSelectedTarget() {
        updatingPositionSliders = true
        val isLandscapeTarget = orientTargetLandscape
        val (maxX, maxY) = getMaxBoundsForOrientation(isLandscapeTarget)
        val (safeMinX, safeMaxX) = getSafeXRangeForOrientation(isLandscapeTarget, maxX)
        val (safeMinY, safeMaxY) = getSafeYRangeForOrientation(isLandscapeTarget, maxY)
        val rawX = if (isLandscapeTarget) {
            prefs.getInt(FloatingVolumeService.KEY_POS_X_LANDSCAPE, safeMinX)
        } else {
            prefs.getInt(FloatingVolumeService.KEY_POS_X_PORTRAIT, safeMaxX)
        }
        val isLeft = rawX <= (safeMinX + safeMaxX) / 2
        val y = (if (isLandscapeTarget) {
            prefs.getInt(FloatingVolumeService.KEY_POS_Y_LANDSCAPE, (maxY * 0.25f).toInt())
        } else {
            prefs.getInt(FloatingVolumeService.KEY_POS_Y_PORTRAIT, (maxY * 0.38f).toInt())
        }).coerceIn(safeMinY, safeMaxY)
        val spanY = (safeMaxY - safeMinY).coerceAtLeast(1)
        val yPct = (((y - safeMinY).toFloat() / spanY) * 100f).toInt().coerceIn(0, 100)
        dockedSideLeft = isLeft
        updateOrientTargetButtonsUi()
        updateDockedSideButtonsUi()
        seekBarPosY.progress = yPct
        updatePositionLabels(isLandscapeTarget, isLeft, y, yPct)

        updateBrightSideButtonsUi()

        updatingPositionSliders = false
        updateOrientationPreviewBox()
    }

    private fun updatePositionLabels(
        isLandscapeTarget: Boolean,
        isLeft: Boolean,
        pxY: Int,
        yPct: Int
    ) {
        val prefix = if (isLandscapeTarget) "Landscape" else "Portrait"
        val sideLabel = if (isLeft) "Left Edge" else "Right Edge"
        tvPreviewHint.text = "$prefix Spot Preview ($sideLabel, $yPct%)"
        tvPosXLabel.text = "$prefix Docked Side: $sideLabel"
        tvPosYLabel.text = "$prefix Vertical (Y): $pxY px ($yPct%)"
    }

    private fun updateOrientationPreviewBox() {
        val isLandscapeTarget = orientTargetLandscape
        val density = resources.displayMetrics.density
        val boxWidthPx = ((if (isLandscapeTarget) 168 else 96) * density).toInt()
        val boxHeightPx = ((if (isLandscapeTarget) 96 else 168) * density).toInt()

        val frameLp = previewScreenFrame.layoutParams
        frameLp.width = boxWidthPx
        frameLp.height = boxHeightPx
        previewScreenFrame.layoutParams = frameLp

        val avoidSafe = prefs.getBoolean(
            FloatingVolumeService.KEY_AVOID_SAFE_ZONES,
            FloatingVolumeService.DEFAULT_AVOID_SAFE_ZONES
        )
        val metrics = resources.displayMetrics
        val shortSide = min(metrics.widthPixels, metrics.heightPixels).coerceAtLeast(1)
        val longSide = max(metrics.widthPixels, metrics.heightPixels).coerceAtLeast(1)
        val targetScreenW = if (isLandscapeTarget) longSide else shortSide
        val targetScreenH = if (isLandscapeTarget) shortSide else longSide
        val currentlyLand = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

        if (avoidSafe && currentlyLand == isLandscapeTarget &&
            (safeInsetLeft > 0 || safeInsetTop > 0 || safeInsetRight > 0 || safeInsetBottom > 0)
        ) {
            previewSafeZoneBox.visibility = View.VISIBLE
            previewSafeZoneBox.background = GradientDrawable().apply {
                setColor(Color.argb(18, 16, 185, 129))
                setStroke(dpI(1), Color.argb(140, 16, 185, 129), 4f * density, 3f * density)
            }
            val safeLp = (previewSafeZoneBox.layoutParams as FrameLayout.LayoutParams).apply {
                leftMargin = ((safeInsetLeft.toFloat() / targetScreenW) * boxWidthPx).toInt()
                topMargin = ((safeInsetTop.toFloat() / targetScreenH) * boxHeightPx).toInt()
                rightMargin = ((safeInsetRight.toFloat() / targetScreenW) * boxWidthPx).toInt()
                bottomMargin = ((safeInsetBottom.toFloat() / targetScreenH) * boxHeightPx).toInt()
            }
            previewSafeZoneBox.layoutParams = safeLp
        } else {
            previewSafeZoneBox.visibility = View.GONE
        }

        if (prefs.getBoolean(FloatingVolumeService.KEY_BRIGHTNESS_HANDLE_ENABLED, false)) {
            previewBrightnessDot.visibility = View.VISIBLE
            val bColor = prefs.getInt(
                FloatingVolumeService.KEY_BRIGHTNESS_COLOR,
                FloatingVolumeService.DEFAULT_BRIGHTNESS_COLOR
            )
            val (maxBX, maxBY) = getMaxBrightnessBoundsForOrientation(isLandscapeTarget)
            val (safeMinBX, safeMaxBX) = getSafeXRangeForOrientation(isLandscapeTarget, maxBX)
            val (safeMinBY, safeMaxBY) = getSafeYRangeForOrientation(isLandscapeTarget, maxBY)
            val rawBX = if (isLandscapeTarget) {
                prefs.getInt(FloatingVolumeService.KEY_BRIGHTNESS_POS_X_LANDSCAPE, safeMaxBX)
            } else {
                prefs.getInt(FloatingVolumeService.KEY_BRIGHTNESS_POS_X_PORTRAIT, safeMinBX)
            }
            val bOnLeft = rawBX <= (safeMinBX + safeMaxBX) / 2
            val rawBY = if (isLandscapeTarget) {
                prefs.getInt(FloatingVolumeService.KEY_BRIGHTNESS_POS_Y_LANDSCAPE, (targetScreenH * 0.30f).toInt())
            } else {
                prefs.getInt(FloatingVolumeService.KEY_BRIGHTNESS_POS_Y_PORTRAIT, (targetScreenH * 0.56f).toInt())
            }.coerceIn(safeMinBY, safeMaxBY)
            val bRad = 6f * density
            previewBrightnessDot.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadii = if (bOnLeft) {
                    floatArrayOf(0f, 0f, bRad, bRad, bRad, bRad, 0f, 0f)
                } else {
                    floatArrayOf(bRad, bRad, 0f, 0f, 0f, 0f, bRad, bRad)
                }
                setColor(bColor)
                setStroke(dpI(1), Color.WHITE)
            }
            val bDotW = (8 * density).toInt()
            val bDotH = (16 * density).toInt()
            previewBrightnessDot.translationX = if (bOnLeft) 0f else (boxWidthPx - bDotW).coerceAtLeast(0).toFloat()
            previewBrightnessDot.translationY = (rawBY.toFloat() / maxBY) * (boxHeightPx - bDotH).coerceAtLeast(0)
        } else {
            previewBrightnessDot.visibility = View.GONE
        }

        val colorInt = prefs.getInt(
            FloatingVolumeService.KEY_OVERLAY_COLOR,
            FloatingVolumeService.DEFAULT_COLOR
        )
        val volOnLeft = dockedSideLeft
        val r = 8f * density
        val dotDrawable = GradientDrawable().apply {
            this.shape = GradientDrawable.RECTANGLE
            cornerRadii = if (volOnLeft) {
                floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
            } else {
                floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r)
            }
            setColor(colorInt)
            setStroke((1.5f * density).toInt().coerceAtLeast(1), Color.WHITE)
        }
        previewDot.background = dotDrawable

        val dotW = (9 * density).toInt()
        val dotH = (22 * density).toInt()
        val maxPreviewX = (boxWidthPx - dotW).coerceAtLeast(0)
        val maxPreviewY = (boxHeightPx - dotH).coerceAtLeast(0)
        previewDot.translationX = if (volOnLeft) 0f else maxPreviewX.toFloat()
        previewDot.translationY = (seekBarPosY.progress / 100f) * maxPreviewY
    }

    private fun updateCurrentOrientationLabel() {
        val isLandscape =
            resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val label = if (isLandscape) "Landscape" else "Portrait"
        tvCurrentOrientation.text = "Active screen orientation: $label"
    }

    private fun refreshSavedPositionsText() {
        val px = prefs.getInt(FloatingVolumeService.KEY_POS_X_PORTRAIT, 0)
        val py = prefs.getInt(FloatingVolumeService.KEY_POS_Y_PORTRAIT, 0)
        val lx = prefs.getInt(FloatingVolumeService.KEY_POS_X_LANDSCAPE, 0)
        val ly = prefs.getInt(FloatingVolumeService.KEY_POS_Y_LANDSCAPE, 0)
        tvSavedPositions.text = "Portrait: ($px, $py) px  |  Landscape: ($lx, $ly) px"
    }

    private fun markTemporarySettingsPause() {
        prefs.edit().putLong(FloatingVolumeService.KEY_TEMP_PAUSE_UNTIL_MS, System.currentTimeMillis() + 15_000L).apply()
    }

    private fun requestOverlayPermissionIfNeeded() {
        if (!Settings.canDrawOverlays(this)) {
            markTemporarySettingsPause()
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            overlayPermissionLauncher.launch(intent)
        } else {
            Toast.makeText(this, "Overlay permission already granted", Toast.LENGTH_SHORT).show()
        }
    }

    private fun isBackgroundAutostartGranted(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    @SuppressLint("BatteryLife")
    private fun requestDirectBatteryOptimization() {
        try {
            markTemporarySettingsPause()
            val directIntent = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")
            )
            autostartPermissionLauncher.launch(directIntent)
            return
        } catch (_: Exception) {
            // Fall through to system battery optimization list
        }
        try {
            markTemporarySettingsPause()
            autostartPermissionLauncher.launch(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            return
        } catch (_: Exception) {
            // Fall through to OEM / App Details fallback
        }
        requestBackgroundAutostartPermission()
    }

    @SuppressLint("BatteryLife")
    private fun requestBackgroundAutostartPermission() {
        if (!isBackgroundAutostartGranted()) {
            try {
                markTemporarySettingsPause()
                val batteryIntent = Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
                autostartPermissionLauncher.launch(batteryIntent)
                return
            } catch (_: Exception) {
                // Fall through to OEM autostart or app details
            }
        }

        val family = OemAutostartHelper.detectFamily()
        val oemIntents = OemAutostartHelper.candidateIntents(packageName, family)

        for (candidate in oemIntents) {
            if (candidate.resolveActivity(packageManager) != null) {
                try {
                    markTemporarySettingsPause()
                    autostartPermissionLauncher.launch(candidate)
                    return
                } catch (_: Exception) {
                    // Continue fallback chain
                }
            }
        }

        FerriteBannerHost.show(
            activity = this,
            message = "Open App Info -> Battery: ${family.steps}",
            tone = FerriteBannerHost.Tone.INFO,
            isDark = isDarkModeActive(),
            durationMs = 6000L
        )
    }

    private fun isUsageAccessGranted(): Boolean {
        val appOps = getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                android.os.Process.myUid(),
                packageName
            )
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                android.os.Process.myUid(),
                packageName
            )
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    private fun requestWriteSettingsPermissionIfNeeded() {
        if (!Settings.System.canWrite(this)) {
            markTemporarySettingsPause()
            val intent = Intent(
                Settings.ACTION_MANAGE_WRITE_SETTINGS,
                Uri.parse("package:$packageName")
            )
            writeSettingsPermissionLauncher.launch(intent)
        } else {
            Toast.makeText(this, "Modify System Settings already granted", Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestUsageAccessPermissionIfNeeded() {
        if (!isUsageAccessGranted()) {
            markTemporarySettingsPause()
            try {
                usageAccessPermissionLauncher.launch(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            } catch (_: Exception) {
                usageAccessPermissionLauncher.launch(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                )
            }
        } else {
            Toast.makeText(this, "Usage Access already granted", Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestNotificationPermissionSmart() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Toast.makeText(this, "Notifications are automatically enabled on this Android version", Toast.LENGTH_SHORT).show()
            return
        }
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            Toast.makeText(this, "Notifications already granted", Toast.LENGTH_SHORT).show()
            return
        }
        val askedBefore = prefs.getBoolean("notif_perm_requested_once", false)
        val canAskDialog = !askedBefore || shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)
        if (canAskDialog) {
            prefs.edit().putBoolean("notif_perm_requested_once", true).apply()
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            // Permanently denied: open Android App Notification Settings directly
            markTemporarySettingsPause()
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                        putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                    }
                )
            }.onFailure {
                runCatching {
                    startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
                    )
                }
            }
        }
    }

    private fun launchFloatingService() {
        val bootCount = FloatingVolumeService.readDeviceBootCount(this)
        prefs.edit()
            .putBoolean(FloatingVolumeService.KEY_USER_WANTED_SERVICE_RUNNING, true)
            .putInt(FloatingVolumeService.KEY_USER_WANTED_BOOT_COUNT, bootCount)
            .apply()
        val serviceIntent = Intent(this, FloatingVolumeService::class.java)
        ContextCompat.startForegroundService(this, serviceIntent)
    }

    private fun restartFloatingService(openTestPanel: Boolean = false) {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Grant Display Over Other Apps permission first", Toast.LENGTH_SHORT).show()
            requestOverlayPermissionIfNeeded()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestNotificationPermissionSmart()
            return
        }
        val bootCount = FloatingVolumeService.readDeviceBootCount(this)
        prefs.edit()
            .putBoolean(FloatingVolumeService.KEY_EDGE_HANDLE_ENABLED, true)
            .putBoolean(FloatingVolumeService.KEY_USER_WANTED_SERVICE_RUNNING, true)
            .putInt(FloatingVolumeService.KEY_USER_WANTED_BOOT_COUNT, bootCount)
            .apply()
        if (!FloatingVolumeService.isInstanceRunning) {
            launchFloatingService()
        } else {
            runCatching {
                ContextCompat.startForegroundService(
                    this,
                    Intent(this, FloatingVolumeService::class.java).apply {
                        action = FloatingVolumeService.ACTION_RESTART_OVERLAY
                    }
                )
            }
        }
        if (openTestPanel) {
            uiHandler.postDelayed({
                if (!isFinishing && !isDestroyed) {
                    runCatching {
                        ContextCompat.startForegroundService(
                            this,
                            Intent(this, FloatingVolumeService::class.java).apply {
                                action = FloatingVolumeService.ACTION_OPEN_PANEL
                            }
                        )
                    }
                    Toast.makeText(
                        this,
                        "Floating control is live! Try Compact/Expand, Lock, or Undo.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }, 350L)
        } else {
            Toast.makeText(this, "Floating service restarted", Toast.LENGTH_SHORT).show()
        }
        updateServiceButtonsUi()
        homeDashboardController?.refresh()
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        return try {
            val enabled = Settings.Secure.getInt(contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
            if (enabled != 1) return false
            val services = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                ?: return false
            val fullName = "$packageName/${FloatingAccessibilityService::class.java.name}"
            val shortName = "$packageName/.FloatingAccessibilityService"
            services.split(":").any {
                it.equals(fullName, ignoreCase = true) || it.equals(shortName, ignoreCase = true)
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun launchAccessibilitySettingsDirect() {
        markTemporarySettingsPause()
        try {
            accessibilityPermissionLauncher.launch(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (_: Exception) {
            accessibilityPermissionLauncher.launch(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            )
        }
    }

    private fun requestAccessibilityPermission() {
        if (isAccessibilityServiceEnabled()) {
            launchAccessibilitySettingsDirect()
            return
        }
        FerriteDialogCompat.showDialog(
            context = this,
            title = "Accessibility Service Privacy Notice",
            message = "What it reads (ONLY when you enable optional automation):\n" +
                "• Active foreground app package name (for Per-App Volume Rules).\n" +
                "• Active screen layout or capture only when you tap Smart Screenshot or AI Orb tools.\n\n" +
                "What it NEVER collects or sends:\n" +
                "• Never reads passwords, keystrokes, private notifications, or banking text.\n" +
                "• Never uploads screen data off-device.\n\n" +
                "This service is completely optional. Volume slider, widgets, and presets work without it.",
            positiveText = "Continue to Settings",
            onPositive = {
                launchAccessibilitySettingsDirect()
            },
            negativeText = "Not Now",
            isDark = isDarkModeActive()
        )
    }

    private fun toggleHomeTorch() {
        if (FloatingVolumeService.isInstanceRunning) {
            try {
                ContextCompat.startForegroundService(
                    this,
                    Intent(this, FloatingVolumeService::class.java).apply {
                        action = FloatingVolumeService.ACTION_TOGGLE_TORCH
                    }
                )
                return
            } catch (_: Exception) {}
        }
        val nextOn = !prefs.getBoolean(FloatingVolumeService.KEY_FLASHLIGHT_ON, false)
        try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val backCameraId = cm.cameraIdList.firstOrNull { id ->
                val chars = cm.getCameraCharacteristics(id)
                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val facingBack = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
                hasFlash && facingBack
            } ?: cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
            if (backCameraId == null) {
                Toast.makeText(
                    this,
                    "No camera flashlight hardware was found on this device. Flashlight shortcuts cannot be used here.",
                    Toast.LENGTH_LONG
                ).show()
                return
            }
            cm.setTorchMode(backCameraId, nextOn)
            prefs.edit().putBoolean(FloatingVolumeService.KEY_FLASHLIGHT_ON, nextOn).apply()
        } catch (e: Exception) {
            Toast.makeText(
                this,
                "Could not toggle flashlight (${e.message ?: "camera in use"}). Close any open camera app and try again.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun toggleHomeExtraDim() {
        val nextOn = ExtraDimActions.toggle(this)
        if (!syncingViews) {
            syncingViews = true
            switchExtraDim.isChecked = nextOn
            syncingViews = false
        }
        if (!FloatingVolumeService.isInstanceRunning) {
            Toast.makeText(this, "Extra Dim saved — start overlay service to apply", Toast.LENGTH_SHORT).show()
        }
    }

    private fun toggleHomeSleepTimer() {
        val rem = SleepTimerActions.getRemainingMs(prefs)
        if (rem > 0L) {
            SleepTimerActions.cancel(this)
            Toast.makeText(this, "Sleep timer cancelled", Toast.LENGTH_SHORT).show()
        } else {
            val mins = prefs.getInt(
                FloatingVolumeService.KEY_SLEEP_TIMER_MINUTES,
                FloatingVolumeService.DEFAULT_SLEEP_TIMER_MINUTES
            ).coerceAtLeast(1)
            SleepTimerActions.start(this, mins)
            Toast.makeText(this, "Sleep timer started: ${mins}m", Toast.LENGTH_SHORT).show()
        }
    }

    private fun handleShortcutIntent(shortcutIntent: Intent?) {
        val safeIntent = shortcutIntent ?: return
        if (appLockManager?.isAppLocked == true) {
            val pendingCopy = Intent(safeIntent)
            pendingUnlockAction = {
                uiHandler.post { handleShortcutIntent(pendingCopy) }
            }
            showSelfLockGate(forSettings = false)
            return
        }
        val attachSketchUriRaw = safeIntent.getStringExtra(EXTRA_ATTACH_SKETCH_URI)
        if (!attachSketchUriRaw.isNullOrBlank()) {
            safeIntent.removeExtra(EXTRA_ATTACH_SKETCH_URI)
            val validToken = SketchMiniActivity.consumeValidReturnToken(SystemClock.elapsedRealtime())
            if (validToken) {
                skipNextAutoRelockOnce = true
            }
            if (!BuildConfig.IS_FULL_EDITION || AppLockManager.isDuressSessionActive() || !validToken) {
                return
            }
            val parsedUri = runCatching { Uri.parse(attachSketchUriRaw) }.getOrNull() ?: return
            selectSlide(1, animate = false)
            ensureTabInitialized(1)
            asmPanelController?.handleOcrImageUri(parsedUri)
            return
        }
        val shortcutPresetId = safeIntent.getStringExtra(DynamicShortcutCompat.EXTRA_SHORTCUT_PRESET_ID)
        if (!shortcutPresetId.isNullOrBlank()) {
            safeIntent.removeExtra(DynamicShortcutCompat.EXTRA_SHORTCUT_PRESET_ID)
            if (!AppLockManager.isDuressSessionActive()) {
                val rawPresets = prefs.getString(FloatingVolumeService.KEY_PRESETS_JSON, "[]") ?: "[]"
                val arr = runCatching { JSONArray(rawPresets) }.getOrNull()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        if (obj.optString("id") == shortcutPresetId) {
                            applyPresetObject(obj)
                            refreshGameHubHeaderUi()
                            updatePresetPriorityStatusRow()
                            break
                        }
                    }
                }
            }
            return
        }
        if (safeIntent.getBooleanExtra(FloatingVolumeWidgetProvider.EXTRA_WIDGET_START_OVERLAY, false)) {
            safeIntent.removeExtra(FloatingVolumeWidgetProvider.EXTRA_WIDGET_START_OVERLAY)
            if (Settings.canDrawOverlays(this)) {
                restartFloatingService(openTestPanel = false)
            } else {
                requestOverlayPermissionIfNeeded()
            }
            return
        }
        val orbSessionId = safeIntent.getStringExtra(FloatingVolumeService.EXTRA_OPEN_CHAT_SESSION_ID)
        if (!orbSessionId.isNullOrBlank()) {
            safeIntent.removeExtra(FloatingVolumeService.EXTRA_OPEN_CHAT_SESSION_ID)
            selectSlide(1, animate = false)
            asmPanelController?.openSharedSession(orbSessionId)
            return
        }
        val chatPrompt = safeIntent.getStringExtra(FloatingVolumeService.EXTRA_OPEN_CHAT_PROMPT)
        if (!chatPrompt.isNullOrBlank()) {
            safeIntent.removeExtra(FloatingVolumeService.EXTRA_OPEN_CHAT_PROMPT)
            selectSlide(1, animate = false)
            asmPanelController?.prefillPrompt(chatPrompt)
            return
        }
        val actionStr = safeIntent.getStringExtra("shortcut_action")
            ?: safeIntent.action
            ?: return
        when (actionStr) {
            FloatingVolumeService.ACTION_TOGGLE_MUTE -> {
                safeIntent.action = null
                safeIntent.removeExtra("shortcut_action")
                if (FloatingVolumeService.isInstanceRunning) {
                    try {
                        ContextCompat.startForegroundService(
                            this,
                            Intent(this, FloatingVolumeService::class.java).apply {
                                action = FloatingVolumeService.ACTION_TOGGLE_MUTE
                            }
                        )
                    } catch (_: Exception) {}
                } else {
                    val streamKey = prefs.getString(FloatingVolumeService.KEY_AUDIO_STREAM, FloatingVolumeService.DEFAULT_STREAM)
                    val stream = when (streamKey) {
                        FloatingVolumeService.STREAM_RING -> AudioManager.STREAM_RING
                        FloatingVolumeService.STREAM_ALARM -> AudioManager.STREAM_ALARM
                        FloatingVolumeService.STREAM_VOICE -> AudioManager.STREAM_VOICE_CALL
                        else -> AudioManager.STREAM_MUSIC
                    }
                    try {
                        val isMuted = audioManager.isStreamMute(stream) || audioManager.getStreamVolume(stream) == 0
                        audioManager.adjustStreamVolume(
                            stream,
                            if (isMuted) AudioManager.ADJUST_UNMUTE else AudioManager.ADJUST_MUTE,
                            AudioManager.FLAG_SHOW_UI
                        )
                    } catch (_: Exception) {}
                }
            }
            FloatingVolumeService.ACTION_TOGGLE_EXTRA_DIM -> {
                safeIntent.action = null
                safeIntent.removeExtra("shortcut_action")
                toggleHomeExtraDim()
            }
            FloatingVolumeService.ACTION_TOGGLE_TORCH -> {
                safeIntent.action = null
                safeIntent.removeExtra("shortcut_action")
                toggleHomeTorch()
            }
            FloatingVolumeService.ACTION_START_SLEEP_TIMER -> {
                safeIntent.action = null
                safeIntent.removeExtra("shortcut_action")
                toggleHomeSleepTimer()
            }
        }
    }

    private fun updatePermissionUi() {
        val overlayOk = Settings.canDrawOverlays(this)
        val autostartOk = isBackgroundAutostartGranted()
        val writeOk = Settings.System.canWrite(this)
        val usageOk = isUsageAccessGranted()
        val accOk = isAccessibilityServiceEnabled()

        val bootWarn = BootRecoveryState.warningBannerText(prefs)
        if (bootWarn != null) {
            val warnSsb = SpannableStringBuilder(bootWarn)
            warnSsb.setSpan(
                ForegroundColorSpan(Color.parseColor("#F59E0B")),
                0,
                warnSsb.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            tvHeaderStatus.text = warnSsb
        } else {
            val overlayPart = if (overlayOk) "Overlay OK" else "Overlay Needed"
            val autoPart = if (autostartOk) "Autostart OK" else "Autostart Tip"
            val ssb = SpannableStringBuilder("$overlayPart · $autoPart")
            ssb.setSpan(
                ForegroundColorSpan(Color.parseColor(if (overlayOk) "#10B981" else "#F59E0B")),
                0,
                overlayPart.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            val autoStartIdx = overlayPart.length + 3
            ssb.setSpan(
                ForegroundColorSpan(Color.parseColor(if (autostartOk) "#10B981" else if (isDarkModeActive()) "#94A3B8" else "#64748B")),
                autoStartIdx,
                ssb.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            tvHeaderStatus.text = ssb
        }
        refreshHeaderTelemetry()

        tvPermissionStatus.text = if (overlayOk) {
            "Overlay permission: Granted"
        } else {
            "Overlay permission: Required (Display over other apps)"
        }

        tvAutostartStatus.text = if (autostartOk) {
            "Background autostart: Granted (Unrestricted battery)"
        } else {
            "Background autostart: Recommended for reboot & background"
        }

        tvWriteSettingsStatus.text = if (writeOk) {
            "Modify system settings (Brightness): Granted"
        } else {
            "Modify system settings (Brightness): Optional · Needed for Brightness Handle"
        }
        btnWriteSettingsPermission.isEnabled = !writeOk
        btnWriteSettingsPermission.alpha = if (writeOk) 0.55f else 1f

        tvUsageAccessStatus.text = if (usageOk) {
            "Usage access (Per-App rules): Granted"
        } else {
            "Usage access (Per-App rules): Optional · Needed for Per-App Presets"
        }
        btnUsageAccessPermission.isEnabled = !usageOk
        btnUsageAccessPermission.alpha = if (usageOk) 0.55f else 1f

        val accConnected = FloatingAccessibilityService.isConnected()
        when {
            accOk && accConnected -> {
                tvAccessibilityStatus.text = "Accessibility (Smart Shot & Nav): Active & Connected (Zero-Prompt)"
                tvAccessibilityStatus.setTextColor(Color.parseColor("#10B981"))
                tvAccessibilityHealthDetail.text =
                    "Zero-prompt instant capture is live. Keep Battery Unrestricted & disable 'Pause app if unused' so Android does not turn it off."
                btnAccessibilityPermission.text = "Accessibility Connected (Open Settings)"
            }
            accOk && !accConnected -> {
                tvAccessibilityStatus.text = "Accessibility: ON in Settings, but Disconnected"
                tvAccessibilityStatus.setTextColor(Color.parseColor("#F59E0B"))
                tvAccessibilityHealthDetail.text =
                    "Android killed or unbound the service while leaving the switch ON. Tap below to toggle Accessibility OFF and back ON once."
                btnAccessibilityPermission.text = "Re-toggle Accessibility (Fix Disconnect)"
            }
            else -> {
                tvAccessibilityStatus.text = "Accessibility: Turned OFF by System (Fallback Active)"
                tvAccessibilityStatus.setTextColor(Color.parseColor("#F43F5E"))
                tvAccessibilityHealthDetail.text =
                    "To stop Android from asking every time: 1) App Info -> ⋮ -> Allow restricted settings & disable 'Pause app if unused'. 2) Set Battery to Unrestricted. 3) Turn Accessibility ON."
                btnAccessibilityPermission.text = "Open Accessibility Service Settings"
            }
        }

        tvHomeServiceHint.visibility = if (overlayOk) View.GONE else View.VISIBLE
        val needsInstantCaptureTip =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !(accOk && accConnected)
        cardHomeAccessibilityTip.visibility = if (needsInstantCaptureTip) View.VISIBLE else View.GONE
        if (accOk && !accConnected) {
            tvHomeAccessibilityTipTitle.text = "Accessibility Disconnected"
            tvHomeAccessibilityTipBody.text =
                "Toggle Accessibility off and back on once to restore 0-popup instant Circle-to-Search."
            btnHomeEnableAccessibility.text = "Fix Instant Capture"
        } else {
            tvHomeAccessibilityTipTitle.text = "Skip the Android Cast Popup"
            tvHomeAccessibilityTipBody.text =
                "Enable Accessibility once so Circle-to-Search captures in 1 tap with zero recording prompts."
            btnHomeEnableAccessibility.text = "Enable Instant Capture"
        }
        viewPermDot.visibility = if (overlayOk) View.GONE else View.VISIBLE

        btnOverlayPermission.isEnabled = !overlayOk
        btnOverlayPermission.alpha = if (overlayOk) 0.55f else 1f
        btnAutostartPermission.text = if (autostartOk) {
            "Background Autostart Granted (Open OEM / Battery)"
        } else {
            "Grant Background Autostart Permission"
        }
        val micOk = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        tvMicPermissionStatus.text = if (micOk) {
            "Microphone (AI Voice Input): Granted"
        } else {
            "Microphone (AI Voice Input): Optional · Needed for voice prompts"
        }
        btnMicPermission.isEnabled = !micOk
        btnMicPermission.alpha = if (micOk) 0.55f else 1f
        btnMicPermission.text = if (micOk) "Microphone Granted" else "Grant Microphone Permission"

        val camOk = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        tvCameraPermissionStatus.text = if (camOk) {
            "Camera (Offline ML Kit OCR): Granted"
        } else {
            "Camera (Offline ML Kit OCR): Optional · Needed for camera text scan"
        }
        btnCameraPermission.isEnabled = !camOk
        btnCameraPermission.alpha = if (camOk) 0.55f else 1f
        btnCameraPermission.text = if (camOk) "Camera Granted" else "Grant Camera Permission"

        val btOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        tvBtPermissionStatus.text = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            "Bluetooth Connect: Granted (Pre-Android 12)"
        } else if (btOk) {
            "Bluetooth Connect (BT Headset Rules): Granted"
        } else {
            "Bluetooth Connect (BT Headset Rules): Optional · Reads headset name"
        }
        btnBtPermission.isEnabled = !btOk
        btnBtPermission.alpha = if (btOk) 0.55f else 1f
        btnBtPermission.text = if (btOk) "Bluetooth Connect Granted" else "Grant Bluetooth Connect Permission"

        btnStartService.isEnabled = true
        refreshSmartShotSessionStatusUi()
    }

    private fun refreshSmartShotSessionStatusUi() {
        val now = System.currentTimeMillis()
        val expiresAt = prefs.getLong(SmartScreenshotController.KEY_PROJECTION_ACTIVE_UNTIL_MS, 0L)
        val keepAliveOn = prefs.getBoolean(
            SmartScreenshotController.KEY_KEEP_PROJECTION_ALIVE,
            SmartScreenshotController.DEFAULT_KEEP_PROJECTION_ALIVE
        )
        val timeoutMin = prefs.getInt(
            SmartScreenshotController.KEY_PROJECTION_TIMEOUT_MIN,
            SmartScreenshotController.DEFAULT_PROJECTION_TIMEOUT_MIN
        )
        val accConnected = FloatingAccessibilityService.isConnected()
        val accInSettings = isAccessibilityServiceEnabled()

        when {
            expiresAt > now -> {
                val remMin = (((expiresAt - now) + 59_999L) / 60_000L).coerceAtLeast(1L)
                tvShotSessionStatus.text = "Fallback Keep-Alive: Active (~${remMin}m idle left · Zero repeat prompts)"
                tvShotSessionStatus.setTextColor(Color.parseColor("#10B981"))
                btnStopCaptureSession.visibility = View.VISIBLE
            }
            accConnected -> {
                tvShotSessionStatus.text = "Capture Engine: Accessibility Connected (Instant · Zero Prompt)"
                tvShotSessionStatus.setTextColor(Color.parseColor("#10B981"))
                btnStopCaptureSession.visibility = View.GONE
            }
            accInSettings -> {
                tvShotSessionStatus.text = "Accessibility Disconnected — Re-toggle in Permissions, or Keep-Alive (${timeoutMin}m) will handle fallback"
                tvShotSessionStatus.setTextColor(Color.parseColor("#F59E0B"))
                btnStopCaptureSession.visibility = View.GONE
            }
            keepAliveOn -> {
                tvShotSessionStatus.text = "Fallback Keep-Alive Ready: asks once, then stays instant for ${timeoutMin}m idle"
                tvShotSessionStatus.setTextColor(Color.parseColor("#38BDF8"))
                btnStopCaptureSession.visibility = View.GONE
            }
            else -> {
                tvShotSessionStatus.text = "Single-Shot Fallback: Android will ask before each capture unless Accessibility is ON"
                tvShotSessionStatus.setTextColor(Color.parseColor("#94A3B8"))
                btnStopCaptureSession.visibility = View.GONE
            }
        }
    }

    private fun refreshGoogleSessionStatusUi() {
        val verified = GoogleLensSearchClient.hasGoogleSessionCookies()
        tvAiGoogleSessionStatus.text = if (verified) {
            "Google AI Mode Session: Verified · Cookies saved"
        } else {
            "Google AI Mode Session: Not verified yet (sign in once for reliable AI Mode)"
        }
        tvAiGoogleSessionStatus.setTextColor(Color.parseColor(if (verified) "#10B981" else "#94A3B8"))
    }

    private fun showGoogleSignInHelperDialog() {
        val density = resources.displayMetrics.density
        val pad = (12 * density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, 0)
        }
        val tvNote = TextView(this).apply {
            text = "Sign in or accept Google consent once. Cookies are shared with the floating AI Search Orb for silent background parsing."
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 0, 0, (8 * density).toInt())
        }
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        val wv = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (430 * density).toInt()
            )
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.loadsImagesAutomatically = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.userAgentString = GoogleLensSearchClient.MOBILE_CHROME_UA
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                cm.setAcceptThirdPartyCookies(this, false)
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: android.webkit.WebResourceRequest?
                ): Boolean {
                    val uri = request?.url ?: return true
                    val scheme = uri.scheme?.lowercase(java.util.Locale.ROOT).orEmpty()
                    val host = uri.host?.lowercase(java.util.Locale.ROOT).orEmpty()
                    if (scheme != "https") return true
                    val allowed = host == "google.com" || host.endsWith(".google.com") ||
                        host == "gstatic.com" || host.endsWith(".gstatic.com") ||
                        host == "googleapis.com" || host.endsWith(".googleapis.com") ||
                        host == "googleusercontent.com" || host.endsWith(".googleusercontent.com")
                    if (!allowed) {
                        runCatching {
                            startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }
                        return true
                    }
                    return false
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    try { CookieManager.getInstance().flush() } catch (_: Exception) {}
                    refreshGoogleSessionStatusUi()
                }
            }
            loadUrl(GoogleLensSearchClient.GOOGLE_AI_MODE_SIGNIN_URL)
        }
        container.addView(tvNote)
        container.addView(wv)

        val dialog = FerriteDialogCompat.showDialog(
            context = this,
            title = "Google AI Mode Sign-In",
            customView = container,
            positiveText = "Done (Save Cookies)",
            onPositive = {
                try { CookieManager.getInstance().flush() } catch (_: Exception) {}
                refreshGoogleSessionStatusUi()
                Toast.makeText(this, "Google session cookies saved", Toast.LENGTH_SHORT).show()
            },
            neutralText = "Clear Session",
            onNeutral = {
                GoogleLensSearchClient.clearGoogleSessionCookies {
                    runOnUiThread {
                        refreshGoogleSessionStatusUi()
                        Toast.makeText(this, "Google session cleared", Toast.LENGTH_SHORT).show()
                    }
                }
            },
            negativeText = "Close",
            isDark = isDarkModeActive(),
            onDismissExtra = {
                try {
                    wv.stopLoading()
                    (wv.parent as? ViewGroup)?.removeView(wv)
                    wv.destroy()
                } catch (_: Exception) {}
                refreshGoogleSessionStatusUi()
            }
        )
        try {
            dialog?.window?.clearFlags(
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
            )
            FerritePlatformCompat.setSoftInputAdjustResizeCompat(dialog?.window)
        } catch (_: Exception) {}
    }

    private fun refreshAiModelManagerUi() {
        refreshGoogleSessionStatusUi()
        val snap = AsmModelOrchestrator.getInstance(this).getSnapshot()
        val loadedName = snap.activeModelName?.takeIf {
            snap.status == AsmRuntimeStatus.READY || snap.status == AsmRuntimeStatus.GENERATING
        }
        val activeName = loadedName ?: localModelManager.getActiveModelName()
        val hasFile = loadedName != null || localModelManager.hasActiveModelFile()
        tvAiActiveModelStatus.text = when {
            loadedName != null -> "Loaded in RAM: $loadedName (${snap.ramUsedMb} MB · ARM64 NEON)"
            hasFile -> "Selected GGUF: $activeName (Open Models tab to load into RAM)"
            else -> "Standby: No active .gguf loaded — open Models tab to import or download"
        }
        tvAiActiveModelStatus.setTextColor(
            Color.parseColor(if (loadedName != null) "#10B981" else if (hasFile) "#38BDF8" else "#94A3B8")
        )
        refreshHeaderTelemetry(snap)
    }

    private fun queryFreeOsRamLabel(): String {
        return try {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val info = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(info)
            val availMb = (info.availMem / (1024L * 1024L)).toInt().coerceAtLeast(0)
            if (availMb >= 1024) {
                String.format(Locale.US, "%.1f GB", availMb / 1024f)
            } else {
                "${availMb} MB"
            }
        } catch (_: Throwable) {
            "--"
        }
    }

    private fun abbreviateHeaderModelName(raw: String): String {
        val cleaned = raw
            .replace(Regex("\\s*\\([^)]*\\)"), "")
            .replace(Regex("-(GGUF|litertlm|Q\\d.*)$", RegexOption.IGNORE_CASE), "")
            .trim()
        return if (cleaned.length <= 10) cleaned else cleaned.take(10).trimEnd()
    }

    private fun refreshHeaderTelemetry(snapshotArg: AsmRuntimeSnapshot? = null) {
        if (!::tvHeaderEnginePill.isInitialized) return
        val dark = isDarkModeActive()
        val freeLabel = queryFreeOsRamLabel()

        val sleepRemMs = if (AppLockManager.isDuressSessionActive()) 0L else SleepTimerActions.getRemainingMs(prefs)
        if (sleepRemMs > 0L) {
            tvHeaderEnginePill.text = "⏱ ${SleepTimerActions.formatCompact(sleepRemMs)}"
            val strokeHex = if (dark) "#F59E0B" else "#D97706"
            tvHeaderEnginePill.background = makePillDrawable(
                fillHex = if (dark) "#1C1406" else "#FFFBEB",
                strokeHex = strokeHex,
                strokeWidthDp = 1,
                radiusDp = 12f
            )
            tvHeaderEnginePill.setTextColor(Color.parseColor(strokeHex))
            return
        }

        if (!BuildConfig.IS_FULL_EDITION) {
            tvHeaderEnginePill.text = "READY"
            tvHeaderEnginePill.background = makePillDrawable(
                fillHex = if (dark) "#0E0E12" else "#F1F5F9",
                strokeHex = if (dark) "#1E1E26" else "#CBD5E1",
                strokeWidthDp = 1,
                radiusDp = 12f
            )
            tvHeaderEnginePill.setTextColor(
                Color.parseColor(if (dark) "#10B981" else "#059669")
            )
            return
        }

        val snap = snapshotArg ?: AsmModelOrchestrator.getInstance(this).getSnapshot()
        val isActive = (snap.status == AsmRuntimeStatus.READY || snap.status == AsmRuntimeStatus.GENERATING) &&
            !snap.activeModelName.isNullOrBlank()
        val isLoading = snap.status == AsmRuntimeStatus.LOADING

        val pillText: String
        val strokeHex: String
        val textHex: String

        when {
            isActive -> {
                val shortModel = abbreviateHeaderModelName(snap.activeModelName ?: "Model")
                val footLabel = if (snap.ramUsedMb >= 1024) {
                    String.format(Locale.US, "%.1f GB", snap.ramUsedMb / 1024f)
                } else {
                    "${snap.ramUsedMb} MB"
                }
                pillText = "$shortModel · $footLabel"
                strokeHex = if (snap.status == AsmRuntimeStatus.GENERATING) {
                    if (dark) "#00E5FF" else "#0891B2"
                } else {
                    if (dark) "#10B981" else "#059669"
                }
                textHex = strokeHex
            }
            isLoading -> {
                pillText = "Loading · $freeLabel"
                strokeHex = if (dark) "#F59E0B" else "#D97706"
                textHex = strokeHex
            }
            else -> {
                pillText = "Standby · $freeLabel"
                strokeHex = if (dark) "#1E1E26" else "#CBD5E1"
                textHex = if (dark) "#00E5FF" else "#0891B2"
            }
        }

        tvHeaderEnginePill.text = pillText
        tvHeaderEnginePill.background = makePillDrawable(
            fillHex = if (dark) "#0E0E12" else "#F1F5F9",
            strokeHex = strokeHex,
            strokeWidthDp = 1,
            radiusDp = 12f
        )
        tvHeaderEnginePill.setTextColor(Color.parseColor(textHex))
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        val decision = MemoryPressureAndroidHelper.evaluate(this, level)
        if (decision.trimIconCache) {
            runCatching { FerriteAppIconCache.onTrimMemory(level) }
        }
        if (decision.trimThumbnails) {
            runCatching { FilesThumbnailLoader.onTrimMemory(level) }
        }
        if (decision.pruneStaging) {
            runCatching { ZArchiverController.pruneStagingDirs(this, forceAll = false) }
            runCatching { VoiceLabController.pruneVoiceLabClips(this, keepCount = SharedMicFanOutCore.MAX_SAVED_CLIPS, activeClipFile = voiceLabController?.getActiveClipFile()) }
        }
        if (decision.unloadHeavyModels || TrimMemoryCompat.shouldUnloadHeavyModels(level)) {
            AsmModelOrchestrator.getInstance(this).onTrimMemory(level)
            runCatching { NativeAsrBridge.unloadIdle() }
        }
    }

    private fun bindPrecisionSlider(
        seekBar: SeekBar,
        minusBtnId: Int,
        plusBtnId: Int,
        step: Int = 1,
        applyValue: (progress: Int, commit: Boolean) -> Unit
    ) {
        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (syncingViews && !fromUser) return
                applyValue(progress, fromUser && !syncingViews)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) = Unit
            override fun onStopTrackingTouch(sb: SeekBar?) = Unit
        })
        findViewById<Button>(minusBtnId)?.setOnClickListener {
            val next = (seekBar.progress - step).coerceIn(0, seekBar.max)
            if (next != seekBar.progress) {
                seekBar.progress = next
            }
            applyValue(next, true)
        }
        findViewById<Button>(plusBtnId)?.setOnClickListener {
            val next = (seekBar.progress + step).coerceIn(0, seekBar.max)
            if (next != seekBar.progress) {
                seekBar.progress = next
            }
            applyValue(next, true)
        }
    }

    private fun restoreActiveSheetContent() {
        val content = activeSheetContentView ?: return
        val origParent = activeSheetOriginalParent
        val origIdx = activeSheetOriginalIndex
        activeSheetContentView = null
        activeSheetOriginalParent = null
        activeSheetOriginalIndex = -1
        (content.parent as? ViewGroup)?.removeView(content)
        content.visibility = View.GONE
        if (origParent != null && content.parent == null) {
            val safeIdx = origIdx.coerceIn(0, origParent.childCount)
            origParent.addView(content, safeIdx)
        }
    }

    private fun dismissActiveBottomSheet() {
        val dlg = activeSheetDialog
        activeSheetDialog = null
        if (dlg != null && dlg.isShowing) {
            runCatching { dlg.dismiss() }
        }
        restoreActiveSheetContent()
    }

    private fun openSectionBottomSheet(
        title: String,
        subtitle: String,
        contentView: View
    ) {
        if (isFinishing || isDestroyed) return
        // Safeguard #2: dismiss any open sheet first to prevent double-tap IllegalStateException
        dismissActiveBottomSheet()

        val origParent = contentView.parent as? ViewGroup
        val origIndex = origParent?.indexOfChild(contentView) ?: -1
        origParent?.removeView(contentView)
        // Double-guard detach in case view was still transiently attached
        (contentView.parent as? ViewGroup)?.removeView(contentView)
        contentView.visibility = View.VISIBLE

        activeSheetContentView = contentView
        activeSheetOriginalParent = origParent
        activeSheetOriginalIndex = origIndex

        val dark = isDarkModeActive()
        val sheetBgColor = Color.parseColor(if (dark) "#0E0E12" else "#FFFFFF")
        val sheetStrokeColor = Color.parseColor(if (dark) "#1E1E26" else "#CBD5E1")
        val handleColor = Color.parseColor(if (dark) "#334155" else "#CBD5E1")
        val titleColor = Color.parseColor(if (dark) "#F2F2F5" else "#0F172A")
        val subColor = Color.parseColor(if (dark) "#9CA3AF" else "#64748B")

        val sheetRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadii = floatArrayOf(
                    dpF(20f), dpF(20f),
                    dpF(20f), dpF(20f),
                    0f, 0f,
                    0f, 0f
                )
                setColor(sheetBgColor)
                setStroke(dpI(1), sheetStrokeColor)
            }
            setPadding(dpI(16), dpI(10), dpI(16), dpI(16))
        }

        // Grabber Pill
        val grabber = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(3f)
                setColor(handleColor)
            }
            layoutParams = LinearLayout.LayoutParams(dpI(40), dpI(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dpI(12)
            }
        }
        sheetRoot.addView(grabber)

        // Header Row (Title + Subtitle + 48dp Close button)
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dpI(12)
            }
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = title
            setTextColor(titleColor)
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
        })
        titleCol.addView(TextView(this).apply {
            text = subtitle
            setTextColor(subColor)
            textSize = 12f
        })
        val btnClose = Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = "✕"
            textSize = 16f
            setTypeface(null, Typeface.BOLD)
            setTextColor(titleColor)
            minWidth = dpI(48)
            minHeight = dpI(48)
            minimumWidth = dpI(48)
            minimumHeight = dpI(48)
            setPadding(0, 0, 0, 0)
            background = makePillDrawable(
                fillHex = if (dark) "#16161D" else "#F1F5F9",
                strokeHex = if (dark) "#1E1E26" else "#CBD5E1",
                radiusDp = 12f
            )
            layoutParams = LinearLayout.LayoutParams(dpI(48), dpI(48)).apply {
                marginStart = dpI(8)
            }
        }
        headerRow.addView(titleCol)
        headerRow.addView(btnClose)
        sheetRoot.addView(headerRow)

        val divider = View(this).apply {
            setBackgroundColor(sheetStrokeColor)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpI(1)).apply {
                bottomMargin = dpI(12)
            }
        }
        sheetRoot.addView(divider)

        // Single ScrollView wrapping non-scrollable LinearLayout contentView (zero nested ScrollViews)
        val maxBodyHeight = (resources.displayMetrics.heightPixels * 0.68f).toInt().coerceAtLeast(dpI(240))
        val bodyScroll = ScrollView(this).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            addView(
                contentView,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        val bodyWrapper = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            addView(bodyScroll)
        }
        sheetRoot.addView(bodyWrapper)
        skinViewTree(sheetRoot, dark)

        // Cap sheet body height cleanly after layout
        bodyScroll.post {
            if (bodyScroll.height > maxBodyHeight) {
                bodyScroll.layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    maxBodyHeight
                )
            }
        }

        val dialog = Dialog(this).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(sheetRoot)
            setCancelable(true)
            setCanceledOnTouchOutside(true)
            window?.apply {
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                setGravity(Gravity.BOTTOM)
                setDimAmount(0.62f)
                FerritePlatformCompat.setSoftInputAdjustResizeCompat(this)
            }
        }

        // Non-compounding bottom insets for navigationBars() + IME inside the Dialog window
        val initSheetL = sheetRoot.paddingLeft
        val initSheetT = sheetRoot.paddingTop
        val initSheetR = sheetRoot.paddingRight
        val initSheetB = sheetRoot.paddingBottom
        dialog.window?.decorView?.let { decor ->
            ViewCompat.setOnApplyWindowInsetsListener(decor) { _, insets ->
                val bottomInset = insets.getInsets(
                    WindowInsetsCompat.Type.navigationBars() or WindowInsetsCompat.Type.ime()
                ).bottom
                sheetRoot.setPadding(initSheetL, initSheetT, initSheetR, initSheetB + bottomInset)
                insets
            }
            ViewCompat.requestApplyInsets(decor)
        }

        btnClose.setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener {
            if (activeSheetDialog === dialog) {
                activeSheetDialog = null
            }
            restoreActiveSheetContent()
            refreshDrillDownScents()
        }
        activeSheetDialog = dialog
        dialog.show()
    }

    private fun refreshDrillDownScents() {
        if (!::tvScentBtRules.isInitialized) return
        val btEnabled = prefs.getBoolean(FloatingVolumeService.KEY_BT_DEVICE_RULES_ENABLED, true)
        val btCount = getSavedBtDeviceRulesArray().length()
        tvScentBtRules.text = if (btEnabled) "$btCount devices ›" else "Off · $btCount ›"

        val appEnabled = prefs.getBoolean(FloatingVolumeService.KEY_PER_APP_RULES_ENABLED, false)
        val appCount = getSavedPerAppRulesArray().length()
        val appScent = if (appEnabled) "$appCount apps ›" else "Off · $appCount ›"
        tvScentPerAppRules.text = appScent
        tvScentAppExclusionsHandle.text = appScent

        val dimSec = prefs.getInt(FloatingVolumeService.KEY_AUTO_DIM_SEC, FloatingVolumeService.DEFAULT_AUTO_DIM_SEC)
        val brightOn = prefs.getBoolean(FloatingVolumeService.KEY_BRIGHTNESS_HANDLE_ENABLED, false)
        val dimText = if (dimSec == 0) "Dim Off" else "Dim ${dimSec}s"
        tvScentAdvHandle.text = "$dimText · ${if (brightOn) "Bright On" else "Bright Off"} ›"

        val react = prefs.getString(LocalAiAgentController.KEY_AI_ORB_REACTIVITY, LocalAiAgentController.DEFAULT_ORB_REACTIVITY) ?: "balanced"
        val fadeMin = prefs.getInt(LocalAiAgentController.KEY_AI_ORB_FADE_DELAY_MIN, LocalAiAgentController.DEFAULT_ORB_FADE_DELAY_MIN)
        val reactLabel = react.replaceFirstChar { it.uppercase() }
        tvScentAdvOrbs.text = "$reactLabel · ${fadeMin}m ›"

        val eqOn = prefs.getBoolean(FloatingVolumeService.KEY_EQ_ENABLED, true)
        val eqPreset = (prefs.getString(FloatingVolumeService.KEY_EQ_PRESET_ID, "flat") ?: "flat")
            .replaceFirstChar { it.uppercase() }
        val bassPct = prefs.getInt(FloatingVolumeService.KEY_EQ_BASS_BOOST_PCT, 20)
        tvScentEq.text = if (eqOn) "$eqPreset · Bass $bassPct% ›" else "Off ›"

        val clipOn = prefs.getBoolean(FloatingVolumeService.KEY_CLIPBOARD_VAULT_ENABLED, true)
        tvScentClipboard.text = if (clipOn) "Active ›" else "Off ›"

        val assistOn = prefs.getBoolean(FloatingVolumeService.KEY_ASSISTIVE_MENU_ENABLED, true)
        val tileCount = getAssistiveActionsList().size
        tvScentAssistive.text = if (assistOn) "$tileCount tiles ›" else "Off ›"

        tvScentBackup.text = "JSON ›"
    }

    private fun confirmAndResetAllDefaults() {
        FerriteDialogCompat.showDialog(
            context = this,
            title = "Reset to Factory Defaults?",
            message = "This will restore default overlay size, opacity, presets, gestures, and theme settings. Downloaded GGUF models are kept.",
            positiveText = "Reset Defaults",
            positiveDestructive = true,
            onPositive = {
                prefs.edit().clear().putBoolean(FloatingVolumeService.KEY_DARK_THEME, true).apply()
                ensureDefaultPositionsExist()
                ensurePresetsExist()
                performFullSettingsResync()
                Toast.makeText(this, "Factory defaults restored", Toast.LENGTH_SHORT).show()
            },
            negativeText = "Cancel",
            isDark = isDarkModeActive()
        )
    }

    private fun registerDynamicScreenOffReceiver() {
        if (screenOffReceiverRegistered) return
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(appLockScreenOffReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(appLockScreenOffReceiver, filter)
            }
            screenOffReceiverRegistered = true
        }
    }

    private fun applyFlagSecurePolicy() {
        val secure = appLockManager?.shouldUseFlagSecure() == true
        if (secure) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        lockSettingsSheet?.setScreenshotProtection(secure)
        zArchiverController?.setScreenshotProtection(secure)
    }

    private fun refreshAppLockBadge() {
        val dark = isDarkModeActive()
        val mgr = appLockManager
        val lockedOrDuress = mgr?.isAppLocked == true
        val configured = mgr?.isConfigured() == true
        btnAppLock.setImageResource(
            if (lockedOrDuress || configured) R.drawable.ic_app_lock else R.drawable.ic_app_lock_open
        )
        btnAppLock.imageTintList = ColorStateList.valueOf(
            Color.parseColor(if (mgr?.duressSessionActive == true) "#94A3B8" else "#2563EB")
        )
        btnAppLock.background = makePillDrawable(
            fillHex = if (dark) "#0E0E12" else "#EFF6FF",
            strokeHex = if (configured && !lockedOrDuress && mgr?.duressSessionActive != true) "#1D4ED8" else if (dark) "#1E1E26" else "#BFDBFE",
            strokeWidthDp = 1,
            radiusDp = 10f
        )
    }

    private fun refreshGameHubHeaderUi() {
        if (!::btnGameHub.isInitialized) return
        val dark = isDarkModeActive()
        val gamingActive = GameHubActivity.isGamingPresetActive(this) && appLockManager?.duressSessionActive != true
        val crosshairActive = CrosshairOverlayController.isCrosshairActive()
        val touchLockActive = CrosshairOverlayController.isTouchLockActive()

        val inactiveBg = if (dark) "#0E0E12" else "#F1F5F9"
        val inactiveStroke = if (dark) "#1E1E26" else "#CBD5E1"
        val activeBg = if (dark) "#071B24" else "#ECFEFF"
        val cyanHex = if (dark) "#06B6D4" else "#0891B2"
        val mutedIconHex = if (dark) "#94A3B8" else "#475569"

        val activePresetId = if (appLockManager?.duressSessionActive == true) {
            ""
        } else {
            prefs.getString(KEY_ACTIVE_PRESET_ID, "") ?: ""
        }
        val resolvedLabel = resolveHeaderPresetShortLabel(activePresetId)
        tvGameModePill.text = resolvedLabel
        val presetHighlighted = gamingActive || (activePresetId.isNotEmpty() && activePresetId != "custom")
        tvGameModePill.setTextColor(Color.parseColor(if (presetHighlighted) cyanHex else mutedIconHex))
        tvGameModePill.background = makePillDrawable(
            fillHex = if (presetHighlighted) activeBg else inactiveBg,
            strokeHex = if (presetHighlighted) cyanHex else inactiveStroke,
            strokeWidthDp = 1,
            radiusDp = 12f
        )

        if (::btnHeaderSearch.isInitialized) {
            btnHeaderSearch.imageTintList = ColorStateList.valueOf(
                Color.parseColor(if (dark) "#CBD5E1" else "#334155")
            )
            btnHeaderSearch.background = makePillDrawable(
                fillHex = inactiveBg,
                strokeHex = inactiveStroke,
                strokeWidthDp = 1,
                radiusDp = 10f
            )
        }

        val sketchColor = Color.parseColor(if (dark) "#CBD5E1" else "#334155")
        btnSketch.setImageDrawable(SketchIcons.create(SketchIcons.Kind.BRUSH, sketchColor))
        btnSketch.background = makePillDrawable(
            fillHex = inactiveBg,
            strokeHex = inactiveStroke,
            strokeWidthDp = 1,
            radiusDp = 10f
        )

        val hubColor = Color.parseColor(if (dark) "#CBD5E1" else "#334155")
        btnGameHub.setImageDrawable(GameHubIcons.create(GameHubIcons.Kind.GAMEPAD, hubColor))
        btnGameHub.background = makePillDrawable(
            fillHex = inactiveBg,
            strokeHex = inactiveStroke,
            strokeWidthDp = 1,
            radiusDp = 10f
        )
    }

    private fun resolveHeaderPresetShortLabel(activePresetId: String): String {
        if (activePresetId.isBlank() || activePresetId == "custom") return "AUTO"
        val raw = prefs.getString(FloatingVolumeService.KEY_PRESETS_JSON, "[]") ?: "[]"
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return PresetPriorityResolver.abbreviateForHeader(activePresetId)
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            if (obj.optString("id") == activePresetId) {
                return PresetPriorityResolver.abbreviateForHeader(obj.optString("name", activePresetId))
            }
        }
        return PresetPriorityResolver.abbreviateForHeader(activePresetId)
    }

    private fun openHeaderSearchSheet() {
        val pairs = mutableListOf<Pair<String, String>>()
        if (!AppLockManager.isDuressSessionActive()) {
            val raw = prefs.getString(FloatingVolumeService.KEY_PRESETS_JSON, "[]") ?: "[]"
            val arr = runCatching { JSONArray(raw) }.getOrNull()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id", "").trim()
                    val name = obj.optString("name", id).trim()
                    if (id.isNotEmpty() && name.isNotEmpty()) pairs.add(id to name)
                }
            }
        }
        val sheet = headerSearchSheet ?: HeaderSearchSheet(
            activity = this,
            prefs = prefs,
            isDarkProvider = { isDarkModeActive() },
            presetPairsProvider = { pairs },
            onSelectHit = { entry -> handleHeaderSearchNavigation(entry) }
        ).also { headerSearchSheet = it }
        sheet.show()
    }

    private fun handleHeaderSearchNavigation(entry: HeaderSearchIndex.SearchEntry) {
        when (entry.targetType) {
            "tab" -> {
                val parts = entry.targetId.split(":")
                val rawTabIdx = parts.getOrNull(0)?.toIntOrNull() ?: 0
                val tabIdx = if (rawTabIdx == 5) 2 else rawTabIdx.coerceIn(0, 4)
                selectSlide(tabIdx)
                val sub = parts.getOrNull(1)?.toIntOrNull()
                if (sub != null) {
                    when (tabIdx) {
                        2 -> {
                            selectStorageSubTab(sub)
                            val pill = parts.getOrNull(2)?.lowercase()
                            if (sub == 0 && pill != null) {
                                val targetPill = when (pill) {
                                    "overview" -> StorageHubSubTab.OVERVIEW
                                    "models" -> StorageHubSubTab.MODELS
                                    "catalog" -> StorageHubSubTab.CATALOG
                                    "library" -> StorageHubSubTab.LIBRARY
                                    "disk" -> StorageHubSubTab.DISK
                                    else -> StorageHubSubTab.OVERVIEW
                                }
                                storageHubController?.switchTab(targetPill)
                            }
                        }
                        4 -> selectMoreSubTab(sub)
                    }
                }
            }
            "sheet" -> {
                when (entry.targetId) {
                    "sleep" -> showQuickSleepTimerSheet()
                    "extradim" -> {
                        ExtraDimActions.toggle(this)
                        FerriteBannerHost.show(this, "Extra Dim toggled", tone = FerriteBannerHost.Tone.INFO, isDark = isDarkModeActive())
                    }
                    "eq" -> openSectionBottomSheet("5-Band Equalizer & Bass Boost", "Lazy hardware EQ", sheetContentEq)
                    "bt" -> openSectionBottomSheet("Bluetooth Device Rules", "Per-headset volume & presets", sheetContentBtRules)
                    "perapp" -> openSectionBottomSheet("App Exclusions & Per-App Rules", "Auto-hide or switch presets", sheetContentPerAppRules)
                    "handle" -> openSectionBottomSheet("Advanced Handle & Edge Controls", "Idle Auto-Dim & OLED shift", sheetContentAdvHandle)
                    "backup" -> {
                        refreshBackupRollbackUi()
                        openSectionBottomSheet("Backup & Restore JSON", "Export, validate & restore", sheetContentBackup)
                    }
                    else -> selectSlide(0)
                }
            }
            "activity" -> {
                if (entry.targetId == "sketch") {
                    guardModuleAccess(AppLockManager.MOD_SKETCH) { startActivity(Intent(this, SketchMiniActivity::class.java)) }
                } else if (entry.targetId == "gamehub") {
                    guardModuleAccess(AppLockManager.MOD_GAME_HUB) { startActivity(Intent(this, GameHubActivity::class.java)) }
                }
            }
            "preset" -> {
                val raw = prefs.getString(FloatingVolumeService.KEY_PRESETS_JSON, "[]") ?: "[]"
                val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    if (obj.optString("id") == entry.targetId) {
                        applyPresetObject(obj)
                        refreshGameHubHeaderUi()
                        updatePresetPriorityStatusRow()
                        FerriteBannerHost.show(this, "Applied ${obj.optString("name", entry.title)}", tone = FerriteBannerHost.Tone.INFO, isDark = isDarkModeActive())
                        return
                    }
                }
            }
            "action" -> {
                if (entry.targetId == "toggle_overlay") layoutHeaderServiceHit.performClick()
            }
        }
    }

    private fun showQuickSleepTimerSheet() {
        val dark = isDarkModeActive()
        val dlg = android.app.Dialog(this)
        dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dlg.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpI(18), dpI(18), dpI(18), dpI(18))
            background = makePillDrawable(if (dark) "#0E0E12" else "#FFFFFF", if (dark) "#262D40" else "#E2E8F0", 1, 18f)
        }
        val rem = SleepTimerActions.getRemainingMs(prefs)
        root.addView(TextView(this).apply {
            text = if (rem > 0L) "Sleep Timer · ${SleepTimerActions.formatCompact(rem)} left" else "Sleep Timer"
            setTextColor(Color.parseColor(if (dark) "#F2F2F5" else "#0F172A"))
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setPadding(0, 0, 0, dpI(12))
        })
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("+5m" to 5, "+15m" to 15, "+30m" to 30).forEach { (label, mins) ->
            val btn = TextView(this).apply {
                text = label
                gravity = android.view.Gravity.CENTER
                setPadding(dpI(14), dpI(10), dpI(14), dpI(10))
                setTextColor(Color.parseColor(if (dark) "#06B6D4" else "#0891B2"))
                setTypeface(null, android.graphics.Typeface.BOLD)
                background = makePillDrawable(if (dark) "#071B24" else "#ECFEFF", if (dark) "#06B6D4" else "#0891B2", 1, 12f)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dpI(6) }
                setOnClickListener {
                    SleepTimerActions.extend(this@MainActivity, mins)
                    refreshHeaderTelemetry()
                    dlg.dismiss()
                }
            }
            row.addView(btn)
        }
        root.addView(row)
        if (rem > 0L) {
            root.addView(TextView(this).apply {
                text = "Cancel Sleep Timer"
                gravity = android.view.Gravity.CENTER
                setPadding(dpI(14), dpI(11), dpI(14), dpI(11))
                setTextColor(Color.parseColor("#FF5A5F"))
                setTypeface(null, android.graphics.Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dpI(10) }
                setOnClickListener {
                    SleepTimerActions.cancel(this@MainActivity)
                    refreshHeaderTelemetry()
                    dlg.dismiss()
                }
            })
        }
        dlg.setContentView(root)
        dlg.show()
    }

    private fun showQuickPresetSwitcherSheet() {
        val dark = isDarkModeActive()
        val duress = AppLockManager.isDuressSessionActive()
        val dlg = android.app.Dialog(this)
        dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dlg.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpI(18), dpI(18), dpI(18), dpI(18))
            background = makePillDrawable(if (dark) "#0E0E12" else "#FFFFFF", if (dark) "#262D40" else "#E2E8F0", 1, 18f)
        }
        val activeId = if (duress) "" else (prefs.getString(KEY_ACTIVE_PRESET_ID, "custom") ?: "custom")
        val manual = !duress && prefs.getBoolean(FloatingVolumeService.KEY_MANUAL_OVERRIDE, false)
        val expMs = prefs.getLong(PresetPriorityResolver.KEY_OVERRIDE_EXPIRES_MS, 0L)
        val btDisc = prefs.getBoolean(PresetPriorityResolver.KEY_OVERRIDE_UNTIL_BT_DISCONNECT, false)
        val safetyOn = prefs.getBoolean(HeadphoneSafetyGuard.KEY_GUARD_ENABLED, false)
        val safetyMax = prefs.getInt(HeadphoneSafetyGuard.KEY_CEILING_PCT, 100)
        val activeCandidate = PresetRuleCandidate(
            activeId,
            resolveHeaderPresetShortLabel(activeId),
            if (manual) "Manual Override" else "Active"
        )
        val resolved = PresetPriorityResolver.resolve(
            PresetPriorityInput(
                nowMs = System.currentTimeMillis(),
                defaultPresetId = "custom",
                defaultPresetName = "Default",
                safetyCapEnabled = safetyOn,
                safetyCapMaxVolumePct = safetyMax,
                requestedVolumePct = 100,
                manualOverride = if (manual) activeCandidate else null,
                manualOverrideExpiresAtMs = expMs,
                manualOverrideUntilBtDisconnect = btDisc,
                btConnected = true
            )
        )
        root.addView(TextView(this).apply {
            text = "Active Preset · ${resolved.presetName}"
            setTextColor(Color.parseColor(if (dark) "#F2F2F5" else "#0F172A"))
            textSize = 15.5f
            setTypeface(null, android.graphics.Typeface.BOLD)
        })
        root.addView(TextView(this).apply {
            text = if (resolved.suppressedReasons.isEmpty()) resolved.reasonLabel else "${resolved.reasonLabel} · Suppressed: ${resolved.suppressedReasons.joinToString(", ")}"
            setTextColor(Color.parseColor(if (dark) "#94A3B8" else "#64748B"))
            textSize = 11.5f
            setPadding(0, dpI(2), 0, dpI(10))
        })

        // Override duration chips
        val durRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dpI(10))
        }
        val btn1Hr = TextView(this).apply {
            text = "For 1 hr"
            gravity = android.view.Gravity.CENTER
            setPadding(dpI(10), dpI(8), dpI(10), dpI(8))
            setTextColor(Color.parseColor(if (dark) "#06B6D4" else "#0891B2"))
            setTypeface(null, android.graphics.Typeface.BOLD)
            background = makePillDrawable(if (dark) "#071B24" else "#ECFEFF", if (dark) "#06B6D4" else "#0891B2", 1, 10f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dpI(6) }
            setOnClickListener {
                prefs.edit()
                    .putBoolean(FloatingVolumeService.KEY_MANUAL_OVERRIDE, true)
                    .putLong(PresetPriorityResolver.KEY_OVERRIDE_EXPIRES_MS, System.currentTimeMillis() + 3600_000L)
                    .putBoolean(PresetPriorityResolver.KEY_OVERRIDE_UNTIL_BT_DISCONNECT, false)
                    .apply()
                FerriteBannerHost.show(this@MainActivity, "Manual override active for 1 hour", tone = FerriteBannerHost.Tone.INFO, isDark = dark)
                dlg.dismiss()
            }
        }
        val btnBt = TextView(this).apply {
            text = "Until BT drop"
            gravity = android.view.Gravity.CENTER
            setPadding(dpI(10), dpI(8), dpI(10), dpI(8))
            setTextColor(Color.parseColor(if (dark) "#CBD5E1" else "#334155"))
            setTypeface(null, android.graphics.Typeface.BOLD)
            background = makePillDrawable(if (dark) "#000000" else "#F8FAFC", if (dark) "#262D40" else "#CBD5E1", 1, 10f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dpI(6) }
            setOnClickListener {
                prefs.edit()
                    .putBoolean(FloatingVolumeService.KEY_MANUAL_OVERRIDE, true)
                    .putLong(PresetPriorityResolver.KEY_OVERRIDE_EXPIRES_MS, 0L)
                    .putBoolean(PresetPriorityResolver.KEY_OVERRIDE_UNTIL_BT_DISCONNECT, true)
                    .apply()
                FerriteBannerHost.show(this@MainActivity, "Override active until BT disconnect", tone = FerriteBannerHost.Tone.INFO, isDark = dark)
                dlg.dismiss()
            }
        }
        val btnClear = TextView(this).apply {
            text = "Auto"
            gravity = android.view.Gravity.CENTER
            setPadding(dpI(10), dpI(8), dpI(10), dpI(8))
            setTextColor(Color.parseColor(if (dark) "#94A3B8" else "#475569"))
            background = makePillDrawable(if (dark) "#000000" else "#F8FAFC", if (dark) "#262D40" else "#CBD5E1", 1, 10f)
            setOnClickListener {
                prefs.edit()
                    .putBoolean(FloatingVolumeService.KEY_MANUAL_OVERRIDE, false)
                    .putLong(PresetPriorityResolver.KEY_OVERRIDE_EXPIRES_MS, 0L)
                    .putBoolean(PresetPriorityResolver.KEY_OVERRIDE_UNTIL_BT_DISCONNECT, false)
                    .apply()
                refreshGameHubHeaderUi()
                updatePresetPriorityStatusRow()
                dlg.dismiss()
            }
        }
        durRow.addView(btn1Hr)
        durRow.addView(btnBt)
        durRow.addView(btnClear)
        root.addView(durRow)

        if (!duress) {
            val raw = prefs.getString(FloatingVolumeService.KEY_PRESETS_JSON, "[]") ?: "[]"
            val arr = runCatching { JSONArray(raw) }.getOrNull() ?: JSONArray()
            val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val pid = obj.optString("id", "").trim()
                val pname = obj.optString("name", pid).trim()
                if (pid.isEmpty()) continue
                val isAct = pid == activeId
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(dpI(10), dpI(9), dpI(10), dpI(9))
                    background = makePillDrawable(
                        if (isAct) (if (dark) "#071B24" else "#ECFEFF") else (if (dark) "#000000" else "#F8FAFC"),
                        if (isAct) (if (dark) "#06B6D4" else "#0891B2") else (if (dark) "#1E1E26" else "#E2E8F0"),
                        1,
                        10f
                    )
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dpI(6) }
                    setOnClickListener {
                        applyPresetObject(obj)
                        DynamicShortcutCompat.syncShortcuts(this@MainActivity, prefs)
                        refreshGameHubHeaderUi()
                        updatePresetPriorityStatusRow()
                        dlg.dismiss()
                    }
                }
                if (isAct) {
                    val dotSize = dpI(7)
                    row.addView(View(this).apply {
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(Color.parseColor(if (dark) "#06B6D4" else "#0891B2"))
                        }
                        layoutParams = LinearLayout.LayoutParams(dotSize, dotSize).apply {
                            marginEnd = dpI(7)
                        }
                    })
                }
                row.addView(TextView(this).apply {
                    text = pname
                    setTextColor(Color.parseColor(if (isAct) (if (dark) "#06B6D4" else "#0891B2") else (if (dark) "#F2F2F5" else "#0F172A")))
                    setTypeface(null, if (isAct) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                row.addView(TextView(this).apply {
                    text = "Export"
                    textSize = 11f
                    setTextColor(Color.parseColor(if (dark) "#94A3B8" else "#475569"))
                    setPadding(dpI(8), dpI(4), dpI(4), dpI(4))
                    setOnClickListener {
                        val json = SinglePresetCodec.exportPreset(obj)
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                        cm?.setPrimaryClip(android.content.ClipData.newPlainText("Ferrite Preset", json))
                        FerriteBannerHost.show(this@MainActivity, "Copied $pname JSON (safety cap excluded)", tone = FerriteBannerHost.Tone.INFO, isDark = dark)
                    }
                })
                listBox.addView(row)
            }
            val scroll = ScrollView(this).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dpI(220))
                addView(listBox)
            }
            root.addView(scroll)
        }

        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dpI(8), 0, 0)
        }
        if (!duress) {
            footer.addView(TextView(this).apply {
                text = "Import JSON"
                gravity = android.view.Gravity.CENTER
                setPadding(dpI(12), dpI(9), dpI(12), dpI(9))
                setTextColor(Color.parseColor(if (dark) "#06B6D4" else "#0891B2"))
                setTypeface(null, android.graphics.Typeface.BOLD)
                setOnClickListener {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                    val clip = cm?.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
                    val res = SinglePresetCodec.importPreset(clip)
                    if (res.isSuccess) {
                        val imported = res.getOrThrow()
                        val raw = prefs.getString(FloatingVolumeService.KEY_PRESETS_JSON, "[]") ?: "[]"
                        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: JSONArray()
                        arr.put(imported)
                        prefs.edit().putString(FloatingVolumeService.KEY_PRESETS_JSON, arr.toString()).apply()
                        DynamicShortcutCompat.syncShortcuts(this@MainActivity, prefs)
                        FerriteBannerHost.show(this@MainActivity, "Imported ${imported.optString("name")} (safety cap kept)", tone = FerriteBannerHost.Tone.INFO, isDark = dark)
                        dlg.dismiss()
                    } else {
                        FerriteBannerHost.show(this@MainActivity, "Clipboard has no valid single-preset JSON", tone = FerriteBannerHost.Tone.WARNING, isDark = dark)
                    }
                }
            })
        }
        footer.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })
        footer.addView(TextView(this).apply {
            text = "Close"
            setPadding(dpI(12), dpI(9), dpI(4), dpI(9))
            setTextColor(Color.parseColor(if (dark) "#94A3B8" else "#64748B"))
            setTypeface(null, android.graphics.Typeface.BOLD)
            setOnClickListener { dlg.dismiss() }
        })
        root.addView(footer)
        dlg.setContentView(root)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val cb = android.window.OnBackInvokedCallback { dlg.dismiss() }
            dlg.setOnDismissListener {
                runCatching { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(cb) }
            }
            runCatching {
                onBackInvokedDispatcher.registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_OVERLAY,
                    cb
                )
            }
        }
        dlg.show()
    }

    private fun handleAppLockSingleTap() {
        val mgr = appLockManager ?: return
        if (!mgr.isConfigured()) {
            lockSettingsSheet?.show(forceSetupWizard = true)
            return
        }
        if (mgr.duressSessionActive) {
            mgr.exitDuressAndLock()
            applyDuressDecoyUiState()
            applyFlagSecurePolicy()
            showSelfLockGate(forSettings = false)
            return
        }
        // Single-tap locks FERRITE UI immediately while keeping ALL floating overlays & daemon running.
        mgr.lockNow()
        applyFlagSecurePolicy()
        refreshAppLockBadge()
        showSelfLockGate(forSettings = false)
    }

    private fun handleAppLockLongPress() {
        val mgr = appLockManager ?: return
        if (!mgr.isConfigured()) {
            lockSettingsSheet?.show(forceSetupWizard = true)
            return
        }
        if (mgr.duressSessionActive) {
            // Strictly non-destructive unconfigured decoy view in Duress Mode.
            lockSettingsSheet?.show(forceSetupWizard = false)
            return
        }
        pendingUnlockAction = {
            mgr.recordSettingsOpened()
            lockSettingsSheet?.show(forceSetupWizard = false)
        }
        showSelfLockGate(forSettings = true)
    }

    private fun showSelfLockGate(forSettings: Boolean) {
        val mgr = appLockManager ?: return
        if (!mgr.isConfigured()) return
        lockGatePurposeSettings = forSettings
        activeLockGateHandle?.dispose()
        activeLockGateHandle = null
        appLockOverlayContainer.removeAllViews()
        appLockOverlayContainer.visibility = View.VISIBLE
        val dark = isDarkModeActive()
        val cfg = mgr.getConfig()

        if (!forSettings && cfg.fakeCrashEnabled) {
            val crashView = LockPromptViews.buildFakeCrashGateView(
                context = this,
                title = "Unfortunately, FERRITE has stopped",
                message = "FERRITE keeps stopping.",
                buttonLabel = "Close app",
                dark = dark,
                allowOwnerBypass = true,
                onCloseClicked = { moveTaskToBack(true) },
                onOwnerBypass = { renderRealLockPrompt(forSettings = false) }
            )
            appLockOverlayContainer.addView(crashView)
        } else {
            renderRealLockPrompt(forSettings = forSettings)
        }
        applyFlagSecurePolicy()
        refreshAppLockBadge()
    }

    private fun renderRealLockPrompt(forSettings: Boolean) {
        val mgr = appLockManager ?: return
        val cfg = mgr.getConfig()
        val dark = isDarkModeActive()
        activeLockGateHandle?.dispose()
        appLockOverlayContainer.removeAllViews()

        val handle = LockPromptViews.buildLockGateView(
            context = this,
            title = if (forSettings) "Verify Access" else "FERRITE Locked",
            subtitle = if (forSettings) "Enter your Master Lock" else "Overlays keep running while locked",
            mode = mgr.getMasterMode(),
            dark = dark,
            scrambleKeypad = cfg.scrambleKeypad,
            invisiblePattern = cfg.invisiblePattern,
            showBiometricButton = cfg.biometricEnabled,
            showCancelButton = forSettings,
            initialLockoutMs = mgr.getRemainingLockoutMs(),
            failedAttemptsCount = cfg.failedCount,
            onRequestDeviceCredential = { launchKeyguardCredentialFallback() },
            onSubmit = { candidate ->
                mgr.verifyMasterOrDuressAsync(candidate, unlockAppOnMatch = !forSettings) { result ->
                    uiHandler.post {
                        if (isFinishing || isDestroyed) return@post
                        when (result.status) {
                            AppLockManager.VerifyStatus.MATCH_MASTER -> {
                                val action = pendingUnlockAction
                                pendingUnlockAction = null
                                dismissSelfLockGate()
                                action?.invoke()
                            }
                            AppLockManager.VerifyStatus.MATCH_DURESS -> {
                                pendingUnlockAction = null
                                dismissSelfLockGate()
                                applyDuressDecoyUiState()
                            }
                            AppLockManager.VerifyStatus.LOCKED_OUT -> {
                                activeLockGateHandle?.showLockout(result.remainingLockoutMs)
                            }
                            AppLockManager.VerifyStatus.BUSY -> Unit
                            else -> {
                                activeLockGateHandle?.showError("Incorrect code (${result.failedCount})")
                            }
                        }
                    }
                }
            },
            onRequestBiometric = { launchSelfLockBiometricOrKeyguard() },
            onCancel = {
                pendingUnlockAction = null
                dismissSelfLockGate()
            }
        )
        activeLockGateHandle = handle
        appLockOverlayContainer.addView(handle.root)
    }

    private fun dismissSelfLockGate() {
        biometricCancelSignal?.cancel()
        biometricCancelSignal = null
        activeLockGateHandle?.dispose()
        activeLockGateHandle = null
        lockGatePurposeSettings = false
        appLockOverlayContainer.removeAllViews()
        appLockOverlayContainer.visibility = View.GONE
        applyFlagSecurePolicy()
        refreshAppLockBadge()
        applyDuressDecoyUiState()
    }

    private fun onBiometricUnlockSuccess() {
        appLockManager?.completeBiometricUnlock()
        val action = pendingUnlockAction
        pendingUnlockAction = null
        dismissSelfLockGate()
        action?.invoke()
    }

    private fun launchSelfLockBiometricOrKeyguard() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching {
                val cancel = CancellationSignal()
                biometricCancelSignal?.cancel()
                biometricCancelSignal = cancel
                val builder = BiometricPrompt.Builder(this)
                    .setTitle("Unlock FERRITE")
                    .setSubtitle("Verify identity to continue")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    builder.setAllowedAuthenticators(
                        BiometricManager.Authenticators.BIOMETRIC_WEAK or
                            BiometricManager.Authenticators.DEVICE_CREDENTIAL
                    )
                } else if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
                    @Suppress("DEPRECATION")
                    builder.setDeviceCredentialAllowed(true)
                } else {
                    builder.setNegativeButton("Use Code", ContextCompat.getMainExecutor(this)) { _, _ -> }
                }
                builder.build().authenticate(
                    cancel,
                    ContextCompat.getMainExecutor(this),
                    object : BiometricPrompt.AuthenticationCallback() {
                        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                            uiHandler.post { onBiometricUnlockSuccess() }
                        }
                        override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                            uiHandler.post {
                                if (errorCode != BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED &&
                                    errorCode != BiometricPrompt.BIOMETRIC_ERROR_CANCELED
                                ) {
                                    launchKeyguardCredentialFallback()
                                }
                            }
                        }
                        override fun onAuthenticationFailed() {
                            uiHandler.post { activeLockGateHandle?.showError("Fingerprint not recognized") }
                        }
                    }
                )
            }.onFailure { launchKeyguardCredentialFallback() }
        } else {
            launchKeyguardCredentialFallback()
        }
    }

    private fun launchKeyguardCredentialFallback() {
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: return
        if (!km.isKeyguardSecure) {
            activeLockGateHandle?.showError("No screen lock configured — use Master code")
            return
        }
        @Suppress("DEPRECATION")
        val intent = km.createConfirmDeviceCredentialIntent("Unlock FERRITE", "Confirm your device screen lock")
        if (intent != null) {
            runCatching { deviceCredentialLauncher.launch(intent) }
                .onFailure { activeLockGateHandle?.showError("Device lock unavailable — use Master code") }
        } else {
            activeLockGateHandle?.showError("Device lock unavailable — use Master code")
        }
    }

    private fun guardModuleAccess(moduleId: String, onAllowed: () -> Unit) {
        val mgr = appLockManager
        if (mgr == null || !mgr.isModuleLocked(moduleId)) {
            onAllowed()
            return
        }
        pendingUnlockAction = {
            mgr.unlockModule(moduleId)
            onAllowed()
        }
        showSelfLockGate(forSettings = true)
    }

    private fun refreshDynamicLauncherShortcuts() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N_MR1) return
        val sm = getSystemService(ShortcutManager::class.java) ?: return
        val mgr = appLockManager
        if (mgr?.duressSessionActive == true || mgr?.isAppLocked == true) {
            runCatching { sm.removeAllDynamicShortcuts() }
            return
        }
        val list = mutableListOf<ShortcutInfo>()
        runCatching {
            val chatIntent = Intent(this, MainActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                putExtra(FloatingVolumeService.EXTRA_OPEN_CHAT_PROMPT, "Quick note")
            }
            list.add(
                ShortcutInfo.Builder(this, "ferrite_dyn_chat")
                    .setShortLabel("Offline AI Chat")
                    .setLongLabel("Open Offline AI Chat")
                    .setIcon(Icon.createWithResource(this, R.mipmap.ic_launcher))
                    .setIntent(chatIntent)
                    .build()
            )
            if (mgr == null || !mgr.isModuleLocked(AppLockManager.MOD_SKETCH)) {
                val sketchIntent = Intent(this, SketchMiniActivity::class.java).apply {
                    action = Intent.ACTION_VIEW
                }
                list.add(
                    ShortcutInfo.Builder(this, "ferrite_dyn_sketch")
                        .setShortLabel("Ferrite Sketch")
                        .setLongLabel("Launch Ferrite Sketch Canvas")
                        .setIcon(Icon.createWithResource(this, R.mipmap.ic_launcher))
                        .setIntent(sketchIntent)
                        .build()
                )
            }
            if (mgr == null || !mgr.isModuleLocked(AppLockManager.MOD_GAME_HUB)) {
                val gameIntent = Intent(this, GameHubActivity::class.java).apply {
                    action = Intent.ACTION_VIEW
                }
                list.add(
                    ShortcutInfo.Builder(this, "ferrite_dyn_gamehub")
                        .setShortLabel("Game Hub")
                        .setLongLabel("Launch Ferrite Game Hub")
                        .setIcon(Icon.createWithResource(this, R.mipmap.ic_launcher))
                        .setIntent(gameIntent)
                        .build()
                )
            }
            sm.dynamicShortcuts = list
        }
    }

    private fun wireV72GestureAndWidgetViews() {
        findViewById<TextView>(R.id.btnGestureScopeAlways)?.setOnClickListener {
            prefs.edit().putString(FloatingVolumeService.KEY_GESTURE_LOCKSCREEN_SCOPE, "always").apply()
            refreshV72GestureAndWidgetViews()
            notifyServiceRefreshAppearance()
        }
        findViewById<TextView>(R.id.btnGestureScopeUnlockedOnly)?.setOnClickListener {
            prefs.edit().putString(FloatingVolumeService.KEY_GESTURE_LOCKSCREEN_SCOPE, "unlocked_only").apply()
            refreshV72GestureAndWidgetViews()
            notifyServiceRefreshAppearance()
        }
        findViewById<TextView>(R.id.btnGestureOrientBoth)?.setOnClickListener {
            prefs.edit().putString(FloatingVolumeService.KEY_GESTURE_ORIENTATION_SCOPE, "both").apply()
            refreshV72GestureAndWidgetViews()
            notifyServiceRefreshAppearance()
        }
        findViewById<TextView>(R.id.btnGestureOrientPortrait)?.setOnClickListener {
            prefs.edit().putString(FloatingVolumeService.KEY_GESTURE_ORIENTATION_SCOPE, "portrait").apply()
            refreshV72GestureAndWidgetViews()
            notifyServiceRefreshAppearance()
        }
        findViewById<TextView>(R.id.btnGestureOrientLandscape)?.setOnClickListener {
            prefs.edit().putString(FloatingVolumeService.KEY_GESTURE_ORIENTATION_SCOPE, "landscape").apply()
            refreshV72GestureAndWidgetViews()
            notifyServiceRefreshAppearance()
        }
        findViewById<SeekBar>(R.id.seekBarWidgetOpacity)?.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val pct = (35 + progress).coerceIn(35, 100)
                findViewById<TextView>(R.id.tvWidgetOpacityValue)?.text = "${pct}%"
                if (fromUser) {
                    prefs.edit().putInt(FloatingVolumeService.KEY_WIDGET_OPACITY_PCT, pct).apply()
                    PresetPickerWidgetProvider.requestRefresh(this@MainActivity)
                    FloatingVolumeWidgetProvider.requestRefresh(this@MainActivity)
                    FloatingSleepTimerWidgetProvider.requestRefresh(this@MainActivity)
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) = Unit
            override fun onStopTrackingTouch(sb: SeekBar?) = Unit
        })
        val tvPadStatus = findViewById<TextView>(R.id.tvGestureTesterStatus)
        val testerPad = findViewById<View>(R.id.viewGestureTesterPad)
        if (testerPad != null) {
            var downX = 0f
            var downY = 0f
            var downTime = 0L
            testerPad.setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = ev.x
                        downY = ev.y
                        downTime = SystemClock.elapsedRealtime()
                        tvPadStatus?.text = "Tracking gesture…"
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        val dx = ev.x - downX
                        val dy = ev.y - downY
                        val dt = SystemClock.elapsedRealtime() - downTime
                        val result = when {
                            abs(dx) > dpF(36f) && abs(dy) > dpF(24f) && dy < 0 -> "Detected: Diagonal Swipe Up"
                            abs(dx) > dpF(36f) && abs(dy) > dpF(24f) && dy > 0 -> "Detected: Diagonal Swipe Down"
                            abs(dx) > dpF(40f) -> "Detected: Inward Flick"
                            dt >= 420L -> "Detected: Long Press (${dt}ms)"
                            else -> "Detected: Quick Tap (${dt}ms)"
                        }
                        tvPadStatus?.text = result
                        v.performClick()
                        true
                    }
                    else -> false
                }
            }
        }
        refreshV72GestureAndWidgetViews()
    }

    private fun refreshV72GestureAndWidgetViews() {
        val lockScope = prefs.getString(FloatingVolumeService.KEY_GESTURE_LOCKSCREEN_SCOPE, "always") ?: "always"
        val orientScope = prefs.getString(FloatingVolumeService.KEY_GESTURE_ORIENTATION_SCOPE, "both") ?: "both"
        findViewById<TextView>(R.id.btnGestureScopeAlways)?.let { styleSegmentedPill(it, lockScope == "always", "#2563EB", "#3B82F6", 10f) }
        findViewById<TextView>(R.id.btnGestureScopeUnlockedOnly)?.let { styleSegmentedPill(it, lockScope == "unlocked_only", "#2563EB", "#3B82F6", 10f) }
        findViewById<TextView>(R.id.btnGestureOrientBoth)?.let { styleSegmentedPill(it, orientScope == "both", "#2563EB", "#3B82F6", 10f) }
        findViewById<TextView>(R.id.btnGestureOrientPortrait)?.let { styleSegmentedPill(it, orientScope == "portrait", "#2563EB", "#3B82F6", 10f) }
        findViewById<TextView>(R.id.btnGestureOrientLandscape)?.let { styleSegmentedPill(it, orientScope == "landscape", "#2563EB", "#3B82F6", 10f) }
        val opacityPct = prefs.getInt(FloatingVolumeService.KEY_WIDGET_OPACITY_PCT, 92).coerceIn(35, 100)
        findViewById<SeekBar>(R.id.seekBarWidgetOpacity)?.progress = (opacityPct - 35).coerceIn(0, 65)
        findViewById<TextView>(R.id.tvWidgetOpacityValue)?.text = "${opacityPct}%"
    }

    /**
     * Believable, strictly non-destructive Duress Decoy Mode.
     * Keeps all 5 bottom navigation tabs visible while displaying clean empty/disconnected decoy views.
     */
    private fun applyDuressDecoyUiState() {
        val active = appLockManager?.duressSessionActive == true
        refreshDynamicLauncherShortcuts()
        if (!active) {
            duressDecoyOverlay?.let { overlay ->
                slideViewport.removeView(overlay)
                duressDecoyOverlay = null
            }
            return
        }
        if (currentSlideIndex == 0) {
            duressDecoyOverlay?.visibility = View.GONE
            return
        }
        val dark = isDarkModeActive()
        val overlay = duressDecoyOverlay ?: FrameLayout(this).apply {
            isClickable = true
            isFocusable = true
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            slideViewport.addView(this)
            duressDecoyOverlay = this
        }
        overlay.visibility = View.VISIBLE
        overlay.setBackgroundColor(Color.parseColor(if (dark) "#000000" else "#F8FAFC"))
        overlay.removeAllViews()

        val (heading, detail) = when (currentSlideIndex) {
            1 -> "No Conversations" to "Start a new chat once a local model is installed."
            2 -> "Storage & ADB Empty" to "Models: 0 installed · Local ADB: Disconnected · Files: Grant storage access to browse."
            3 -> "Default Controls" to "Customize floating handle, orb, and panel preferences."
            else -> "Settings" to "No extra profiles or exported backups found."
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dpI(28), dpI(48), dpI(28), dpI(28))
        }
        box.addView(TextView(this).apply {
            text = heading
            textSize = 17f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(if (dark) "#F2F2F5" else "#0F172A"))
            gravity = Gravity.CENTER
        })
        box.addView(TextView(this).apply {
            text = detail
            textSize = 13f
            setTextColor(Color.parseColor(if (dark) "#9CA3AF" else "#64748B"))
            gravity = Gravity.CENTER
            setPadding(0, dpI(8), 0, 0)
        })
        overlay.addView(
            box,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )
    }

    override fun onDestroy() {
        uiHandler.removeCallbacksAndMessages(null)
        FerriteBannerHost.dismiss()
        if (screenOffReceiverRegistered) {
            runCatching { unregisterReceiver(appLockScreenOffReceiver) }
            screenOffReceiverRegistered = false
        }
        biometricCancelSignal?.cancel()
        biometricCancelSignal = null
        activeLockGateHandle?.dispose()
        activeLockGateHandle = null
        lockSettingsSheet?.dismiss()
        lockSettingsSheet = null
        dismissActiveBottomSheet()
        activeBackupDialogs.forEach { d -> runCatching { if (d.isShowing) d.dismiss() } }
        activeBackupDialogs.clear()
        runCatching { backupIoExecutor.shutdownNow() }
        voiceLabController?.releaseAll()
        voiceLabController = null
        guidedSetupController?.detach()
        guidedSetupController = null
        homeDashboardController?.detach()
        homeDashboardController = null
        customizeTabController?.detach()
        customizeTabController = null
        moreTabController?.detach()
        moreTabController = null
        androidToolboxController?.detach()
        androidToolboxController = null
        dataExportHubController?.detach()
        dataExportHubController = null
        systemToolsController?.detach()
        systemToolsController = null
        zArchiverController?.detach()
        zArchiverController = null
        CrosshairOverlayController.removeStateListener(gameHubOverlayStateListener)
        headerOrchestratorListener?.let { listener ->
            runCatching { AsmModelOrchestrator.getInstance(this).removeListener(listener) }
        }
        headerOrchestratorListener = null
        asmPanelController?.detach()
        asmPanelController = null
        appStorageManagerController?.detach()
        appStorageManagerController = null
        headerSearchSheet?.dismiss()
        headerSearchSheet = null
        storageHubController = null
        super.onDestroy()
    }

    enum class BackPressStep {
        CONSUME_SELF_LOCK,
        DISMISS_LOCK_SETTINGS,
        DISMISS_FILES_UTILITY,
        HANDLE_ACTIVE_TAB,
        RETURN_HOME,
        EXIT_ACTIVITY
    }

    companion object {
        /** Pure-JVM testable deterministic Back-Press priority chain. */
        fun resolveBackPressStep(
            selfLockVisible: Boolean,
            lockSettingsOpen: Boolean,
            filesUtilitySheetOpen: Boolean,
            activeTabConsumesBack: Boolean,
            currentSlideIndex: Int
        ): BackPressStep = when {
            selfLockVisible -> BackPressStep.CONSUME_SELF_LOCK
            lockSettingsOpen -> BackPressStep.DISMISS_LOCK_SETTINGS
            filesUtilitySheetOpen -> BackPressStep.DISMISS_FILES_UTILITY
            activeTabConsumesBack -> BackPressStep.HANDLE_ACTIVE_TAB
            currentSlideIndex != 0 -> BackPressStep.RETURN_HOME
            else -> BackPressStep.EXIT_ACTIVITY
        }

        const val EXTRA_ATTACH_SKETCH_URI = "extra_attach_sketch_uri"
        private const val KEY_ACTIVE_PRESET_ID = "active_preset_id"
        private const val KEY_STORAGE_SUB_TAB = "storage_hub_sub_tab_idx"
        private const val STATE_SLIDE_INDEX = "state_slide_index"
        private const val STATE_STORAGE_SUB_TAB = "state_storage_sub_tab"
        private const val STATE_CUSTOMIZE_SUB_TAB = "state_customize_sub_tab"
        private const val STATE_MORE_SUB_TAB = "state_more_sub_tab"
        private const val STATE_EDITOR_EXPANDED = "state_editor_expanded"
        private const val STATE_EDIT_PRESET_ID = "state_edit_preset_id"
        private const val MIN_WIDTH_DP = 12
        private const val MAX_WIDTH_DP = 48
        private const val MIN_HEIGHT_DP = 48
        private const val MAX_HEIGHT_DP = 180
        private const val MIN_ALPHA_PCT = 0
        private const val MAX_ALPHA_PCT = 100
    }
}
