package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.analytics.UsageAnalytics
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.ble.SdkGlassesRegistry
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.backhandler.BackHandler
import androidx.compose.ui.uikit.ComposeUIViewControllerConfiguration
import androidx.compose.ui.uikit.OnFocusBehavior
import androidx.compose.ui.window.ComposeUIViewController
import com.fersaiyan.cyanbridge.shared.appearance.AppearanceSettingsStore
import com.fersaiyan.cyanbridge.shared.glasses.GlassesDashboardAction
import com.fersaiyan.cyanbridge.shared.glasses.GlassesDashboardUiState
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelsPlatformFeatures
import com.fersaiyan.cyanbridge.shared.navigation.AppDestination
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.ui.CyanBridgeApp
import com.fersaiyan.cyanbridge.shared.ui.DeviceBindScreen
import com.fersaiyan.cyanbridge.shared.ui.LocalPlatformBackHandler
import com.fersaiyan.cyanbridge.shared.ui.PlatformBackHandler
import com.fersaiyan.cyanbridge.shared.ui.SystemBackHandler
import com.fersaiyan.cyanbridge.shared.ui.glasses.GlassesControlsGuideScreen
import com.fersaiyan.cyanbridge.shared.ui.localmodels.LocalModelTestScreen
import com.fersaiyan.cyanbridge.shared.ui.localmodels.LocalModelsConfigureScreen
import com.fersaiyan.cyanbridge.shared.ui.onboarding.OnboardingScreen
import com.fersaiyan.cyanbridge.shared.ui.theme.CyanBridgeMaterialTheme
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppDialogHost
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppDialogs
import com.fersaiyan.cyanbridge.shared.voiceprofile.IosVoiceEnrollment
import com.fersaiyan.cyanbridge.shared.voiceprofile.IosVoiceEnrollmentScreen
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import platform.UIKit.UIAccessibilityIsVoiceOverRunning

/**
 * Initialize CyanBridgeServices with iOS implementations and return the ComposeUIViewController.
 */
/**
 * Keyboard: shared screens pad themselves with imePadding, so UIKit must not also pan the whole
 * view up (that pushed the chat composer to the top and hid the history and back button).
 * Back: UIKit's left-edge swipe drives SystemBackHandler in shared sub-screens. Since Compose
 * Multiplatform 1.13 the edge-swipe recognizer turns on by itself while a back handler is enabled
 * (the old enableBackGesture switch is gone).
 */
@OptIn(ExperimentalComposeUiApi::class)
private fun ComposeUIViewControllerConfiguration.cyanBridgeDefaults() {
    onFocusBehavior = OnFocusBehavior.DoNothing
}

fun MainViewController() = ComposeUIViewController(configure = { cyanBridgeDefaults() }) {
    // It may already run: iOS can start the app in the background before there is a view.
    val controller = remember { IosAppHost.controller() }
    val dashboardState by controller.dashboardState.collectAsState()
    IosCyanBridgeApp(
        controller = controller,
        dashboardState = dashboardState,
    )
}

/** Used only by the simulator screenshot harness to exercise each root route. */
fun MainViewControllerForDestination(destination: String) = ComposeUIViewController(configure = { cyanBridgeDefaults() }) {
    val controller = remember { IosAppHost.controller() }
    val dashboardState by controller.dashboardState.collectAsState()
    // "local-models" or "local-models:<search>" opens Settings ▸ Local for screenshots.
    remember(destination) {
        // "preview:<file in Documents>" opens the QuickLook preview used by chat photos.
        if (destination.startsWith("preview:")) {
            controller.launchAfterStart { IosMediaPlatform.openMedia(PlatformFilePaths.dataDirectory() + "/" + destination.substringAfter(':')) }
        }
        // "photo-cycle": regular photo, AI photo turn, regular photo — checks the glasses still
        // report the camera after an AI turn.
        if (destination == "photo-cycle") controller.launchAfterStart { controller.debugPhotoCycle() }
        // "ai-photo": same as tapping Test description (checks the AI photo resolution).
        if (destination == "ai-photo") {
            controller.launchAfterStart { scopeDelayedTestImageQuestion(controller) }
        }
        // "chat:<thread id>" opens that conversation.
        if (destination.startsWith("chat:")) SharedChatHooks.initialThreadId = destination.substringAfter(':')
        if (destination.startsWith("local-models")) {
            IosLocalModels.open(initialQuery = destination.substringAfter(':', "").takeIf { it.isNotBlank() })
        }
    }
    IosCyanBridgeApp(
        controller = controller,
        initialDestination = when (destination.substringBefore(':')) {
            "local-models" -> AppDestination.SETTINGS
            "chat" -> AppDestination.CHATS
            "chats" -> AppDestination.CHATS
            "media" -> AppDestination.MEDIA
            "plugins" -> AppDestination.PLUGINS
            "settings" -> AppDestination.SETTINGS
            else -> AppDestination.GLASSES
        },
        dashboardState = dashboardState,
    )
}

@Composable
private fun IosCyanBridgeApp(
    controller: IosAppController,
    dashboardState: GlassesDashboardUiState,
    initialDestination: AppDestination = AppDestination.GLASSES,
) {
    val appearanceStore = remember {
        AppearanceSettingsStore(
            preferences = AppPrefs.Appearance.store(),
            dynamicColorAvailable = false,
        )
    }
    var appearanceSettings by remember { mutableStateOf(appearanceStore.load()) }

    // Outside the language key below, so a language change on the welcome card keeps the flow.
    val onboarding = remember {
        IosProductAnalytics.installUsage()
        iosOnboardingFlow().also { if (!it.isCompleted) it.countStep() }
    }
    val setupDone = onboarding.isCompleted
    IosAccessibilityAndResumeEvents {
        onboarding.onScreenReaderChanged(UIAccessibilityIsVoiceOverRunning())
        // Android onAppOpened / onGlassesStart: resume a killed download, then the one-time model / Live dialogs.
        if (!onboarding.isCompleted) UsageAnalytics.recorder?.onForeground()
        if (onboarding.isCompleted) {
            // Android ProductAnalyticsLifecycle: the daily heartbeat on coming to the front (after the sharing choice).
            IosProductAnalytics.onForeground()
            IosLocalModels.resumeInterruptedDownload()
            IosLiveVoiceTip.maybeShow()
            // Android 2.6.1: a free cloud offer that came while the app was in the background shows now.
            IosFreeCloudOffer.showPending()
            IosAppUpdate.onForeground(busy = IosProductAnalytics.isAsking || IosLiveVoiceTip.isShowing || AppDialogs.isShowing)
        }
    }
    // Bluetooth starts (and iOS asks for it) from the glasses step on first run; at once afterwards.
    LaunchedEffect(setupDone) {
        if (setupDone) {
            controller.bleManager.activate()
            IosProductAnalytics.onForeground()
            IosLocalModels.resumeInterruptedDownload()
            IosLiveVoiceTip.maybeShow()
        }
    }

    // Re-keying on the language rebuilds the tree so Compose resources pick up the new locale.
    key(IosAppLanguage.selectedId) {
    CompositionLocalProvider(
        LocalPlatformBackHandler provides IosBackHandler,
        com.fersaiyan.cyanbridge.shared.ui.chat.LocalChatMathRenderer provides IosKatexRenderer,
    ) {
    CyanBridgeMaterialTheme(settings = appearanceSettings) {
        if (!setupDone) {
            Box(modifier = Modifier.fillMaxSize()) {
                IosOnboardingFlow(onboarding, controller, onPurposeAnswered = { appearanceSettings = appearanceStore.load() })
                DeviceBindOverlay(controller)
                AppDialogHost()
            }
            return@CyanBridgeMaterialTheme
        }
        Box(modifier = Modifier.fillMaxSize()) {
            CyanBridgeApp(
                initialDestination = initialDestination,
                dashboardState = dashboardState,
                onDashboardAction = controller::handle,
                appearanceSettings = appearanceSettings,
                onAppearanceSettingsChange = { nextSettings ->
                    appearanceStore.save(nextSettings)
                    appearanceSettings = appearanceStore.load()
                },
                onAppearanceReset = {
                    appearanceStore.reset()
                    appearanceSettings = appearanceStore.load()
                },
                useSharedDestinations = true,
                // Settings ▸ Subscription: Pro account sign-in, status and models (IosProSubscription.kt).
                proSubscriptionContent = { onBack -> IosProSubscriptionDestination(onBack, onStartGeminiLive = { controller.startGeminiLive() }) },
                // The Plugins tab with the native plugins iOS runs (Android parity); Tasker-based ones are left out.
                // Accessible mode's "Repeat answer": through the glasses when connected, else the phone speaker.
                onSpeakText = controller::speakAloud,
                // "Hey Cyan, modo live" from a button; the Live card over every screen has Stop.
                onStartLive = { controller.startGeminiLive() },
            )
            DeviceBindOverlay(controller)
            // Gemini Live status card (Connecting / Listening / Speaking, Stop) over every screen while it runs.
            com.fersaiyan.cyanbridge.shared.live.IosGeminiLiveOverlay()
            if (IosLocalModels.isOpen) {
                SystemBackHandler { IosLocalModels.handle(com.fersaiyan.cyanbridge.shared.localmodels.LocalModelsAction.Back) }
                LocalModelsConfigureScreen(
                    state = IosLocalModels.uiState,
                    onAction = IosLocalModels::handle,
                    features = LocalModelsPlatformFeatures(studioBridge = false, mtp = false, runtimeTuning = false),
                    onCatalogSearchQueryChange = IosLocalModels::onCatalogSearchQueryChange,
                )
            }
            // "Test model now" (Android LocalModelTestDestination): the shared performance test over the screen.
            IosLocalModels.modelTest?.let { test ->
                SystemBackHandler { IosLocalModels.closeModelTest() }
                val testState by test.state.collectAsState()
                LocalModelTestScreen(state = testState, onBack = IosLocalModels::closeModelTest)
            }
            // Settings ▸ Glasses controls, "Tutorial: glasses features" and the walkthrough (Android GLASSES_CONTROLS).
            if (IosGlassesGuide.isOpen) {
                SystemBackHandler { IosGlassesGuide.close() }
                GlassesControlsGuideScreen(
                    media = IosGlassesGuide.media,
                    loading = IosGlassesGuide.loading,
                    inTour = IosGlassesGuide.inTour,
                    tourIndex = IosGlassesGuide.tourIndex,
                    speakingId = IosGlassesGuide.speakingId,
                    onTourIndex = IosGlassesGuide::showTourStep,
                    onRead = IosGlassesGuide::toggleSpeech,
                    onSeeAll = IosGlassesGuide::seeAll,
                    onBack = IosGlassesGuide::close,
                    systemReducedMotion = IosGlassesGuide.systemReducedMotion,
                    loop = { video, still, play, modifier -> IosGuideLoop(video, still, play, modifier) },
                )
            }
            // Android asks about analytics sharing first (in the install-reason question); the other one-time dialogs wait.
            IosProductAnalytics.Dialog(
                otherDialogShown = IosLocalModels.isOpen || IosGlassesGuide.isOpen || AppDialogs.isShowing ||
                    onboarding.screen is OnboardingScreen.VisionOffer,
            )
            // Android 2.6.0: "no local model downloaded" (download / Gemini Live / later), else the Live voice tip, once.
            IosLiveVoiceTip.Dialog(
                otherDialogShown = IosLocalModels.isOpen || IosGlassesGuide.isOpen || AppDialogs.isShowing ||
                    IosProductAnalytics.isAsking || onboarding.screen is OnboardingScreen.VisionOffer,
                startGeminiLive = { controller.startGeminiLive() },
            )
            // Android 2.6.1 FreeCloudOffer: download a model or start the trial (with the day's first free cloud question
            // and at the daily limit).
            IosFreeCloudOffer.Dialog(
                otherDialogShown = IosLocalModels.isOpen || IosFreeCloudOffer.subscriptionOpen || IosLiveVoiceTip.isShowing ||
                    IosProductAnalytics.isAsking || IosGlassesGuide.isOpen || AppDialogs.isShowing || onboarding.screen is OnboardingScreen.VisionOffer,
            )
            // The offer's trial choice: Settings ▸ Subscription over the app (Android opens the Pro screen).
            if (IosFreeCloudOffer.subscriptionOpen) {
                IosProSubscriptionDestination(
                    onBack = IosFreeCloudOffer::closeSubscription,
                    onStartGeminiLive = { controller.startGeminiLive() },
                )
            }
            if (IosDailySummary.isOpen) IosDailySummaryScreen()
            // Settings ▸ Voice profile ▸ Enroll: the enrollment screen over the app.
            if (IosVoiceEnrollment.isOpen) {
                IosVoiceEnrollmentScreen(
                    stepIndex = null,
                    stepCount = null,
                    onBack = IosVoiceEnrollment::close,
                    onNext = IosVoiceEnrollment::close,
                )
            }
            // VoiceOver came on after setup: the vision-assistance offer, once, over the app.
            if (onboarding.screen is OnboardingScreen.VisionOffer) {
                IosOnboardingFlow(onboarding, controller, onPurposeAnswered = { appearanceSettings = appearanceStore.load() })
            }
            // Material 3 dialogs and notices asked for by Settings, Chats and the platform code (Android:
            // ExpressiveDialogs and Toasts), over everything else.
            AppDialogHost()
        }
    }
    }
    }
}

/** Android opens its device bind screen for Scan; iOS shows the same shared screen on top. */
@Composable
private fun DeviceBindOverlay(controller: IosAppController) {
    val bind = controller.deviceBindState.collectAsState().value ?: return
    SystemBackHandler { controller.closeDeviceBind() }
    DeviceBindScreen(
        devices = bind.devices,
        isScanning = bind.isScanning,
        connectingDevice = bind.connectingDevice,
        selectedClass = bind.selectedClass,
        onScan = controller::startDeviceScan,
        // Only builds that register the Meta toolkit offer Meta pairing (SdkGlassesSetup.metaGlassesEnabled).
        onPairMetaGlasses = if (SdkGlassesRegistry.isAvailable(DeviceClass.META_RAYBAN)) controller::pairMetaGlasses else null,
        onSelectDevice = controller::selectDevice,
        onSelectedClassChange = controller::selectDeviceClass,
        onConfirmConnection = controller::confirmConnection,
        onConfirmManualProtocol = controller::confirmManualProtocol,
        onConfirmAqcProtocol = controller::confirmAqcProtocol,
        onDismissConnection = controller::dismissConnection,
        onBack = { controller.closeDeviceBind() },
    )
}

/** UIKit's back swipe (Compose Multiplatform BackHandler) for shared sub-screens. */
private object IosBackHandler : PlatformBackHandler {
    @OptIn(ExperimentalComposeUiApi::class)
    @Composable
    override fun Handle(enabled: Boolean, onBack: () -> Unit) = BackHandler(enabled, onBack)
}

/** Screenshot harness: waits for QCSDK to attach, then runs Test description. */
private fun scopeDelayedTestImageQuestion(controller: IosAppController) {
    kotlinx.coroutines.MainScope().launch {
        delay(5_000L)
        controller.handle(GlassesDashboardAction.TestImageQuestion)
    }
}
