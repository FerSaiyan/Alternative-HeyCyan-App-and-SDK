package com.fersaiyan.cyanbridge.shared.glasses

import androidx.compose.runtime.Composable
import com.fersaiyan.cyanbridge.bridge.core.GlassesCapability
import com.fersaiyan.cyanbridge.shared.devices.GlassesFamilyProfile
import com.fersaiyan.cyanbridge.shared.devices.GlassesManagerGating
import com.fersaiyan.cyanbridge.shared.devices.GlassesManagerGating.Action
import com.fersaiyan.cyanbridge.shared.media.rtsp.LiveVideoProfile
import com.fersaiyan.cyanbridge.shared.navigation.AppDestination
import com.fersaiyan.cyanbridge.shared.plugins.NativePluginShortcutAction
import com.fersaiyan.cyanbridge.shared.plugins.NativePluginShortcutUiState

/**
 * Platform-neutral presentation state for the glasses dashboard. Android BLE,
 * Wi-Fi Direct, media, and service work stay behind the screen's callbacks.
 */
data class GlassesDashboardUiState(
    val connectionLabel: String = "Disconnected",
    val deviceClassLabel: String = "Unknown",
    val batteryPercent: Int? = null,
    val showBattery: Boolean = false,
    /** Null: the glasses' audio is paired, still being paired, or unknown. */
    val audioPairing: GlassesAudioPairing? = null,
    val storageLabel: String = "--",
    val showStorage: Boolean = false,
    val deviceInfoLabel: String? = null,
    val transfer: GlassesTransferUiState = GlassesTransferUiState(),
    val meeting: GlassesMeetingUiState = GlassesMeetingUiState(),
    val nativePluginShortcut: NativePluginShortcutUiState? = null,
    val assistantMode: GlassesAssistantMode = GlassesAssistantMode.PHONE_ASSISTANT,
    val aiWakeWordRoute: AiWakeWordRoute = AiWakeWordRoute.DEFAULT,
    val imageQueryEnabled: Boolean = true,
    val imageQueryLabel: String = "Test image AI description",
    val imageThumbnailQualitySdkValue: Int = 4,
    val imageThumbnailQualityLabel: String = "Clearer",
    val showGeminiLiveImageDelay: Boolean = false,
    /** The "Start Gemini Live now" button (Android): Live with the user's usual mode, also where no local model runs. */
    val showStartGeminiLive: Boolean = false,
    val geminiLiveImageDelaySeconds: Int = 0,
    /** iOS: the third Live image choice is a photo every 30 s (no glasses video), not live video. */
    val geminiLivePeriodicPhotos: Boolean = false,
    /** MoYoung: live video takes the glasses' microphone away, so Live listens on the phone. */
    val geminiLiveVideoUsesPhoneMic: Boolean = false,
    val wearingDetectionEnabled: Boolean? = null,
    /** The glasses' wake word switch; null hides it. */
    val voiceWakeUpEnabled: Boolean? = null,
    /** The "Audio" button of the SDK camera controls. */
    val showSdkAudioRecording: Boolean = false,
    /** The live preview in the SDK glasses' panel (MoYoung on Android). */
    val showSdkLivePreview: Boolean = false,
    val videoRecordingDurationSeconds: Int? = null,
    val videoRecordingDurationOptionsSeconds: List<Int> = emptyList(),
    val audioRecordingDurationSeconds: Int? = null,
    val audioRecordingDurationOptionsSeconds: List<Int> = emptyList(),
    val showHeyCyanControls: Boolean = false,
    val showEyevueControls: Boolean = false,
    val showTuneBudsControls: Boolean = false,
    /** The "Tutorial: glasses features" entry to the controls guide (HeyCyan glasses, Android host). */
    val controlsGuideAvailable: Boolean = false,
    val isVideoRecording: Boolean = false,
    val isAudioRecording: Boolean = false,
    val showCaptureSettings: Boolean = false,
    val showMediaSync: Boolean = true,
    /** The "Count" button of the media controls. */
    val showMediaCount: Boolean = true,
    val showAiWakeWordRouting: Boolean = false,
    /** The Gemini / ChatGPT image-automation setup button (Android-only external automation). */
    val showExternalAutomationSetup: Boolean = true,
    /** Media on the glasses; when set, the status card lists them with icons instead of storageLabel. */
    val mediaCounts: GlassesMediaCounts? = null,
    val showAdvancedControls: Boolean = false,
    val showAdvancedLocalAgent: Boolean = false,
    val showAdvancedDeviceInfo: Boolean = false,
    val showAdvancedDeviceVolume: Boolean = false,
    val showAdvancedImageQuality: Boolean = false,
    val showAdvancedDeveloperTools: Boolean = false,
    /** The pull-mode OTA test (debug builds only; release builds refused it with a toast). */
    val showPullOtaTest: Boolean = false,
    val showAdvancedOta: Boolean = false,
    /** The device-info button that opens the family's own firmware update screen (Mentra Live). */
    val showSdkFirmwareUpdate: Boolean = false,
    val showMetaRaybanControls: Boolean = false,
    val showMeizuMyvuControls: Boolean = false,
    val showMemoMindControls: Boolean = false,
    /** The Mentra SDK display-glasses panel. */
    val showMentraDisplayControls: Boolean = false,
    /** Assistant, photo, video, count and sync for a family without a section of its own (MoYoung; on iOS Mentra Live too). */
    val showSdkCameraControls: Boolean = false,
    /** The device info's "Sync time" button; false when the family cannot do it. */
    val showSyncTime: Boolean = true,
    val advancedExpanded: Boolean = false,
    val agentStatus: String = "Unknown",
    val agentLastError: String = "(none)",
    /** iOS: the last notice, already translated, for accessible mode's home (toasts are missed without sight). */
    val hostNotice: String? = null,
    val metaRayban: MetaRaybanUiState = MetaRaybanUiState(),
    val meizuMyvu: MeizuMyvuUiState = MeizuMyvuUiState(),
    val memoMind: MemoMindUiState = MemoMindUiState(),
    val mentraDisplay: MentraDisplayUiState = MentraDisplayUiState(),
    val ota: OtaSectionUiState = OtaSectionUiState(),
    /** The EyeVue/TuneBuds firmware section; null for HeyCyan (it uses [ota]) and families without one. */
    val familyOta: FamilyOtaUiState? = null,
    val firmwarePatchRequest: FirmwarePatchRequestUiState? = null,
    val livePreview: LivePreviewUiState = LivePreviewUiState(),
    val wifiAdbDebug: WifiAdbDebugUiState = WifiAdbDebugUiState(),
    val showTransportPermissionDialog: Boolean = false,
    val transportPermissionFeature: String? = null,
)

data class GlassesTransferUiState(
    val isVisible: Boolean = false,
    val flowLabel: String = "--",
    val countsLabel: String = "Photos: --  Videos: --  Audio: --",
    val detail: String = "Idle",
    /** Null represents indeterminate progress. */
    val progress: Float? = null,
    /** The sync ended and the card only shows its result: its button closes it instead of stopping a sync. */
    val isFinished: Boolean = false,
)

/**
 * The HeyCyan media sync flows a user can pick. Platform adapters retain the BLE, Wi-Fi Direct
 * and HTTP implementation for each. Settings stores the remembered choice by [name], so entries
 * must never be renamed.
 */
enum class GlassesSyncFlow(
    val label: String,
    val description: String,
    val experimental: Boolean = false,
) {
    OFFICIAL_HEYCYAN(
        label = "HeyCyan app flow",
        description = "Vendor-like strict BLE + P2P sync",
    ),

    /** The v2.3.0 resolver: glasses-reported IPs with retry, then a /24 scan, within 45 s. */
    CUSTOM(
        label = "Custom flow",
        description = "CyanBridge resolver: the glasses-reported IP first, then a local subnet scan",
    ),

    /**
     * Checkpoint recovery that learns the working route per phone and glasses; when the reported
     * IP does not answer it scans the group's /24 and remembers the address it found.
     */
    ADAPTIVE(
        label = "Adaptive flow",
        description = "Checkpoint recovery that learns the reliable route for this phone and glasses; " +
            "if the reported IP does not answer, it scans the Wi-Fi Direct network and remembers the address",
        experimental = true,
    ),

    /**
     * The phone joins the glasses' own hotspot instead of Wi-Fi Direct (the vendor apps' "AP import").
     * The default for AQC glasses, whose Allwinner Wi-Fi side prefers or only supports it.
     */
    HOTSPOT(
        label = "Hotspot flow",
        description = "The phone joins the glasses' own Wi-Fi hotspot (no Wi-Fi Direct); the default for AQC glasses",
        experimental = true,
    ),
    ;

    companion object {
        /** The remembered choice; null (ask every time) for a missing or unknown value. */
        fun fromStoredName(name: String?): GlassesSyncFlow? = entries.firstOrNull { it.name == name }
    }
}

data class GlassesMeetingUiState(
    val isRecording: Boolean = false,
    val sourceLabel: String = "(not recording)",
    val timerIndex: Int = 0,
    val bannerLabel: String = "",
)

enum class GlassesAssistantMode {
    PHONE_ASSISTANT,
    CUSTOM_AI_PROVIDER,
}

enum class AiWakeWordRoute {
    VOICE_QUESTION,
    IMAGE_QUESTION;

    companion object {
        /** The default (nothing chosen yet) is the photo question: the photo first, then the spoken question. */
        val DEFAULT: AiWakeWordRoute = IMAGE_QUESTION

        fun fromRaw(raw: String?): AiWakeWordRoute =
            entries.firstOrNull { it.name == raw?.trim()?.uppercase() } ?: DEFAULT
    }
}

data class MetaRaybanUiState(
    val registrationLabel: String = "Not registered",
    val sessionLabel: String = "Idle",
    val streamLabel: String = "Stopped",
    val selectedDeviceName: String? = null,
    val availableDeviceCount: Int = 0,
    val setupGuidance: String? = null,
    val lastError: String? = null,
    val metaAiInstalled: Boolean = true,
    val displayCapable: Boolean = false,
    val displayActive: Boolean = false,
    val canRegister: Boolean = true,
    val canUnregister: Boolean = false,
    val canStartSession: Boolean = true,
    val canStopSession: Boolean = false,
    val canStartStream: Boolean = true,
    val canStopStream: Boolean = false,
    val canCapturePhoto: Boolean = false,
    val hasCapturedPhoto: Boolean = false,
    /** The path Meta AI took on the last registration, shown with the device info. */
    val registrationPath: MetaRegistrationPath = MetaRegistrationPath.UNKNOWN,
    /**
     * iOS: show the Developer Mode / email setup choice in this panel (Android shows it on
     * MetaPairingActivity), with [registrationPhase] and [appIdConfigured] feeding it.
     */
    val showSetupChoice: Boolean = false,
    val registrationPhase: MetaRegistrationPhase = MetaRegistrationPhase.NOT_REGISTERED,
    val appIdConfigured: Boolean = true,
    /** The email-invite path (CyanBridge's Meta release channel): failures then also offer Request access. */
    val inviteMode: Boolean = false,
    /** iOS: the button that stores a photo from the glasses in the gallery; null hides it. */
    val photoToGalleryLabel: String? = null,
)

data class MeizuMyvuUiState(
    val connectionLabel: String = "Disconnected",
    val protocolState: String = "IDLE",
    val deviceName: String? = null,
    val batteryPercent: Int? = null,
    val lastError: String? = null,
    val canConnect: Boolean = true,
    val canDisconnect: Boolean = false,
    val canSend: Boolean = false,
)

/**
 * The MemoMind panel. Texts that only this panel shows arrive in [labels] from the platform host
 * (Android string resources), so the shared dashboard resources stay unchanged.
 */
data class MemoMindUiState(
    val connectionLabel: String = "Disconnected",
    val deviceName: String? = null,
    /** Model and firmware, for example "H001Y  1.0.0.267". */
    val detail: String? = null,
    val batteryPercent: Int? = null,
    /** Microphone test progress or result; null when no test ran. */
    val microphoneLabel: String? = null,
    val lastError: String? = null,
    val canConnect: Boolean = true,
    val canDisconnect: Boolean = false,
    val canSend: Boolean = false,
    val forwardingNotifications: Boolean = false,
    val labels: MemoMindPanelLabels = MemoMindPanelLabels(),
)

data class MemoMindPanelLabels(
    val description: String = "MemoMind connects over Classic Bluetooth. Pair the glasses in Bluetooth settings and close the official MemoMind app first.",
    val clearDisplay: String = "Clear display",
    val testMicrophone: String = "Test microphone",
    val forwardNotificationsOn: String = "Forwarding notifications",
    val forwardNotificationsOff: String = "Forward notifications",
    /** The Web plugins entry; hosts without a Web plugin runtime leave it null and the button is hidden. */
    val webPlugins: String? = null,
)

/**
 * The panel of display glasses that run through the Mentra SDK (G1, G2, Mentra Display, NIMO, AR99).
 * Texts arrive in [labels] from the platform host.
 */
data class MentraDisplayUiState(
    /** The model name, for example "Even Realities G2". */
    val title: String = "Display glasses",
    val canSend: Boolean = false,
    val forwardingNotifications: Boolean = false,
    val labels: MentraDisplayPanelLabels = MentraDisplayPanelLabels(),
)

data class MentraDisplayPanelLabels(
    val description: String = "Assistant answers, plugins and forwarded notifications appear on the glasses.",
    val showTestText: String = "Show test text",
    val clearDisplay: String = "Clear display",
    val forwardNotificationsOn: String = "Forwarding notifications",
    val forwardNotificationsOff: String = "Forward notifications",
)

/** Actions of the Mentra display panel (one dashboard action, see [GlassesDashboardAction.MentraDisplayPanel]). */
enum class MentraDisplayPanelCommand {
    SHOW_TEST_TEXT,
    CLEAR_DISPLAY,
    TOGGLE_NOTIFICATION_FORWARDING,
}

/** Actions of the MemoMind panel (one dashboard action, see [GlassesDashboardAction.MemoMindPanel]). */
enum class MemoMindPanelCommand {
    CONNECT,
    DISCONNECT,
    SEND_TEST_NOTIFICATION,
    SHOW_TEST_TEXT,
    CLEAR_DISPLAY,
    COMFORT_BRIGHTNESS,
    TEST_MICROPHONE,
    TOGGLE_NOTIFICATION_FORWARDING,
    OPEN_WEB_PLUGINS,
}

data class OtaSectionUiState(
    val stateLabel: String = "Idle",
    val detail: String = "",
    val progress: Int? = null,
    val canStart: Boolean = true,
    val canCancel: Boolean = false,
)

enum class OtaTargetSelection(val label: String, val description: String) {
    V821_WIFI("Wi-Fi chip (.swu)", "V821 Linux — patches rootfs/init scripts"),
    JIELI_BLE("BLE chip (.bin)", "JieLi SoC — patches LED/shutter/event firmware"),
}

/** Where the selected target's firmware image comes from. */
enum class OtaFirmwareSource(
    val label: String,
    val description: String,
) {
    PERSONAL_FILE(
        label = "Personal firmware files",
        description = "Choose both local files: Wi-Fi .swu, then BLE .bin",
    ),
    STEALTH_CATALOG(
        label = "Stealth server copy",
        description = "Resolve approved exact-base patches for both chips",
    ),
    DEBUG_CATALOG(
        label = "Debug server copy",
        description = "Resolve exact-version lab patches for both chips",
    ),
    ;

    companion object {
        /**
         * The sources the update dialog offers. Owner decision 2026-12-04: the server copies (LED and debug catalogs)
         * are hidden; custom builds are e-mailed and installed from the downloaded files ([PERSONAL_FILE]).
         */
        val offered: List<OtaFirmwareSource> = listOf(PERSONAL_FILE)
    }
}

/** Which chips an update from the user's own files writes; each one needs its own file. */
enum class OtaChips { CAMERA, BLUETOOTH, BOTH }

/** Exact target-chip details collected when the relay has no approved patch. */
data class FirmwarePatchRequestUiState(
    val source: OtaFirmwareSource,
    val target: OtaTargetSelection,
    val targetHardwareVersion: String,
    val targetFirmwareVersion: String,
    val wifiHardwareVersion: String,
    val wifiFirmwareVersion: String,
    val bleHardwareVersion: String,
    val bleFirmwareVersion: String,
    val relayMessage: String,
    val suggestedContactEmail: String = "",
    val isSubmitting: Boolean = false,
    val submissionError: String? = null,
)

data class LivePreviewUiState(
    val isAvailable: Boolean = false,
    val stateLabel: String = "Idle",
    val detail: String = "",
    val detailMaxLines: Int = 2,
    val isScanning: Boolean = false,
    val isPlaying: Boolean = false,
    val streamUrl: String? = null,
    val canStart: Boolean = true,
    val canStop: Boolean = false,
    /** Section title and description from the platform host; null keeps the built-in texts. */
    val title: String? = null,
    val description: String? = null,
    /** Label of the broadcast button; null hides it (families without [GlassesCapability.LIVE_BROADCAST]). */
    val broadcastLabel: String? = null,
    /** Video the family renders itself while playing, for hosts whose video slot does not cover it. */
    val inlineVideo: InlineLiveVideo? = null,
    /** Stream quality controls; null hides them (everything but debug builds with HeyCyan glasses). */
    val quality: LiveQualityUiState? = null,
)

/** Whether the connected glasses let the phone choose the live stream quality; known once a stream opened. */
enum class LiveQualitySupport { UNKNOWN, SUPPORTED, UNSUPPORTED }

data class LiveQualityUiState(
    /** The user's choice; null keeps the glasses' own quality. */
    val selected: LiveVideoProfile? = null,
    val support: LiveQualitySupport = LiveQualitySupport.UNKNOWN,
    /** What the glasses say they stream now. */
    val active: LiveVideoProfile? = null,
    /** Video data actually arriving, measured by the phone. */
    val measuredKbps: Int? = null,
    /** The glasses kept [active] instead of [selected]. */
    val refused: Boolean = false,
)

/** Live video a glasses family draws inside the live preview section (Mentra Live on Android). */
interface InlineLiveVideo {
    @Composable
    fun Content()
}

data class WifiAdbDebugUiState(
    val isAvailable: Boolean = false,
    val stateLabel: String = "Idle",
    val detail: String = "",
    val glassesIp: String? = null,
    val relayEndpoints: List<String> = emptyList(),
    val preferredCommand: String = "",
    val canStart: Boolean = true,
    val canStop: Boolean = false,
)

/**
 * Applies the selected family's capability gating ([GlassesManagerGating]) to the dashboard.
 *
 * @param livePreview the selected family's live preview state; ignored unless the family
 *   declares [GlassesCapability.LIVE_PREVIEW].
 */
fun GlassesDashboardUiState.withFamilyGating(
    family: GlassesFamilyProfile,
    aiWakeWordRoute: AiWakeWordRoute,
    isDebugBuild: Boolean,
    livePreview: LivePreviewUiState?,
): GlassesDashboardUiState {
    val model = GlassesManagerGating.UiModel(GlassesManagerGating.visibleActions(family))
    val showBattery = model.isVisible(Action.STATUS_BATTERY)
    val showStorage = model.isVisible(Action.STATUS_STORAGE)
    return copy(
        showHeyCyanControls = model.isVisible(Action.HEY_CYAN_EXTRAS),
        showEyevueControls = model.isVisible(Action.EYEVUE_CONTROLS),
        showTuneBudsControls = model.isVisible(Action.TUNEBUDS_CONTROLS),
        showSdkCameraControls = model.isVisible(Action.MOYOUNG_CONTROLS),
        showCaptureSettings = model.isVisible(Action.CAPTURE_SETTINGS),
        showSdkAudioRecording = family.supports(GlassesCapability.ONBOARD_AUDIO_RECORDING),
        showSdkLivePreview = model.isVisible(Action.MOYOUNG_CONTROLS) && family.supports(GlassesCapability.LIVE_PREVIEW),
        showMediaSync = true,
        showAiWakeWordRouting = model.isVisible(Action.AI_WAKE_WORD_ROUTING),
        showAdvancedControls = model.isVisible(Action.ADVANCED_CONTROLS),
        showAdvancedLocalAgent = model.isVisible(Action.ADVANCED_LOCAL_AGENT),
        showAdvancedDeviceInfo = model.isVisible(Action.ADVANCED_DEVICE_INFO),
        showAdvancedDeviceVolume = model.isVisible(Action.ADVANCED_DEVICE_VOLUME),
        showAdvancedImageQuality = model.isVisible(Action.ADVANCED_IMAGE_QUALITY),
        showAdvancedDeveloperTools = model.isVisible(Action.ADVANCED_DEVELOPER_TOOLS),
        showPullOtaTest = isDebugBuild && model.isVisible(Action.ADVANCED_DEVELOPER_TOOLS),
        showAdvancedOta = model.isVisible(Action.ADVANCED_OTA),
        showSdkFirmwareUpdate = model.isVisible(Action.ADVANCED_SDK_FIRMWARE_UPDATE),
        deviceInfoLabel = deviceInfoLabel.takeIf {
            model.isVisible(Action.TUNEBUDS_CONTROLS) || model.isVisible(Action.MOYOUNG_CONTROLS)
        },
        firmwarePatchRequest = firmwarePatchRequest.takeIf {
            model.isVisible(Action.ADVANCED_OTA)
        },
        familyOta = FamilyOtaUiState.familyOf(family.deviceClass)
            ?.takeIf { model.isVisible(Action.ADVANCED_OTA) }
            ?.let { firmwareFamily -> familyOta?.takeIf { it.family == firmwareFamily } ?: FamilyOtaUiState(firmwareFamily) },
        aiWakeWordRoute = aiWakeWordRoute,
        showMetaRaybanControls = model.isVisible(Action.META_RAYBAN_CONTROLS),
        showMeizuMyvuControls = model.isVisible(Action.MEIZU_MYVU_CONTROLS),
        showMemoMindControls = model.isVisible(Action.MEMOMIND_CONTROLS),
        showMentraDisplayControls = model.isVisible(Action.MENTRA_DISPLAY_CONTROLS),
        showBattery = showBattery,
        showStorage = showStorage,
        storageLabel = if (showStorage) storageLabel else "--",
        wifiAdbDebug = wifiAdbDebug.copy(
            isAvailable = isDebugBuild &&
                model.isVisible(Action.WIFI_ADB_DEBUG),
        ),
        livePreview = livePreview
            ?.takeIf { family.supports(GlassesCapability.LIVE_PREVIEW) }
            ?.let { if (family.supports(GlassesCapability.LIVE_BROADCAST)) it else it.copy(broadcastLabel = null) }
            ?: LivePreviewUiState(),
    )
}

/** What the dashboard says about the glasses' Bluetooth audio while only the app's own link is up. */
enum class GlassesAudioPairing {
    /** The automatic pairing did not work: offer the in-app button (Android). */
    PAIR_IN_APP,

    /** Pairing after the button was pressed. */
    PAIRING,

    /** Only the phone's settings can pair it (iOS has no API for it). */
    PAIR_IN_SETTINGS,
}

/** User intents emitted by the portable dashboard presentation. */
sealed interface GlassesDashboardAction {
    data class Navigate(val destination: AppDestination) : GlassesDashboardAction
    data object Scan : GlassesDashboardAction
    data object Reconnect : GlassesDashboardAction
    data object Disconnect : GlassesDashboardAction

    /** Pairs the connected glasses' Bluetooth audio ([GlassesDashboardUiState.audioPairing]). */
    data object PairGlassesAudio : GlassesDashboardAction
    data class SelectMeetingTimer(val index: Int) : GlassesDashboardAction
    data object StartMeetingCapture : GlassesDashboardAction
    data object StopMeetingCapture : GlassesDashboardAction
    data class RunNativePluginShortcut(val action: NativePluginShortcutAction) : GlassesDashboardAction
    data class SelectAssistantMode(val mode: GlassesAssistantMode) : GlassesDashboardAction
    data class SetAiWakeWordRoute(val route: AiWakeWordRoute) : GlassesDashboardAction
    data class SelectImageThumbnailQuality(val sdkValue: Int) : GlassesDashboardAction
    data class SetGeminiLiveImageDelay(val seconds: Int) : GlassesDashboardAction
    data object RefreshRecordingSettings : GlassesDashboardAction
    data class SetWearingDetection(val enabled: Boolean) : GlassesDashboardAction
    data class SetVoiceWakeUp(val enabled: Boolean) : GlassesDashboardAction
    data class SetVideoRecordingDuration(val seconds: Int) : GlassesDashboardAction
    data class SetAudioRecordingDuration(val seconds: Int) : GlassesDashboardAction
    data object TestVoiceQuestion : GlassesDashboardAction
    data object TestImageQuestion : GlassesDashboardAction
    data object OpenExternalImageAutomationDiagnostics : GlassesDashboardAction
    data object StartGeminiLive : GlassesDashboardAction
    data object CapturePhoto : GlassesDashboardAction
    data object ToggleVideo : GlassesDashboardAction
    data object StartAudioRecording : GlassesDashboardAction
    data object RequestMediaCount : GlassesDashboardAction
    data object StartSync : GlassesDashboardAction
    data object StopSync : GlassesDashboardAction
    data object ToggleAdvanced : GlassesDashboardAction

    /** Opens the controls guide of the connected glasses. */
    data object OpenControlsGuide : GlassesDashboardAction
    data object StartAgent : GlassesDashboardAction
    data object StopAgent : GlassesDashboardAction
    data object RunAgentDemo : GlassesDashboardAction
    data object RequestBattery : GlassesDashboardAction
    data object RequestVersion : GlassesDashboardAction
    data object SyncTime : GlassesDashboardAction
    data object RequestVolume : GlassesDashboardAction
    data object OpenSdkFirmwareUpdate : GlassesDashboardAction
    data object AddDeviceListener : GlassesDashboardAction
    data object StartClassicBluetoothScan : GlassesDashboardAction
    data object DumpOtaInfo : GlassesDashboardAction
    data object TestPullOta : GlassesDashboardAction
    data class RequestOtaFirmware(val source: OtaFirmwareSource, val chips: OtaChips = OtaChips.BOTH) : GlassesDashboardAction
    data class SubmitFirmwarePatchRequest(val contactEmail: String) : GlassesDashboardAction
    data object DismissFirmwarePatchRequest : GlassesDashboardAction
    data object CancelOta : GlassesDashboardAction

    /** The EyeVue/TuneBuds firmware section ([FamilyOtaUiState]). */
    data class FamilyFirmware(val command: FamilyFirmwareCommand) : GlassesDashboardAction
    data object StartLivePreview : GlassesDashboardAction
    data object StopLivePreview : GlassesDashboardAction

    /** Null keeps the glasses' own quality ([LiveQualityUiState]). */
    data class SetLiveVideoQuality(val profile: LiveVideoProfile?) : GlassesDashboardAction
    data object OpenLiveBroadcast : GlassesDashboardAction
    data object RequestStartWifiAdbDebug : GlassesDashboardAction
    data object StopWifiAdbDebug : GlassesDashboardAction
    data object MetaRegister : GlassesDashboardAction
    data object MetaOpenPairing : GlassesDashboardAction
    data object MetaOpenMetaAi : GlassesDashboardAction
    data object MetaUnregister : GlassesDashboardAction
    data object MetaStartSession : GlassesDashboardAction
    data object MetaStopSession : GlassesDashboardAction
    data object MetaStartStream : GlassesDashboardAction
    data object MetaStopStream : GlassesDashboardAction
    data object MetaCapturePhoto : GlassesDashboardAction
    data object MetaViewPhoto : GlassesDashboardAction
    data object MetaStartDisplay : GlassesDashboardAction
    data object MetaStopDisplay : GlassesDashboardAction
    data object MetaSendDiagnostics : GlassesDashboardAction
    data object MeizuConnect : GlassesDashboardAction
    data object MeizuDisconnect : GlassesDashboardAction
    data object MeizuSendTestNotification : GlassesDashboardAction
    data object MeizuShowTestTeleprompter : GlassesDashboardAction
    data object MeizuSyncClock : GlassesDashboardAction
    data object MeizuSetComfortBrightness : GlassesDashboardAction
    data class MemoMindPanel(val command: MemoMindPanelCommand) : GlassesDashboardAction
    data class MentraDisplayPanel(val command: MentraDisplayPanelCommand) : GlassesDashboardAction
    data object DismissTransportPermissionDialog : GlassesDashboardAction
    data object RequestTransportPermission : GlassesDashboardAction
}

data class GlassesMediaCounts(val photos: Int, val videos: Int, val audio: Int)
