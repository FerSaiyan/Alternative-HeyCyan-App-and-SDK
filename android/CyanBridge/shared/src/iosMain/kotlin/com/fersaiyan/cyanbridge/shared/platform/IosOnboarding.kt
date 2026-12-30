package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.analytics.UsageAnalytics
import com.fersaiyan.cyanbridge.shared.plugins.SharedNativePlugins
import com.fersaiyan.cyanbridge.shared.ui.ascii.RadarScene
import com.fersaiyan.cyanbridge.shared.ui.ascii.GpuScene
import com.fersaiyan.cyanbridge.shared.ui.ascii.FeaturesScene
import com.fersaiyan.cyanbridge.shared.ui.ascii.DoneScene
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.icons.AppIcon
import com.fersaiyan.cyanbridge.shared.ui.SystemBackHandler
import com.fersaiyan.cyanbridge.shared.ui.onboarding.FeatureOnboardingScreen
import com.fersaiyan.cyanbridge.shared.ui.onboarding.OnboardingChoice
import com.fersaiyan.cyanbridge.shared.ui.onboarding.OnboardingFeatures
import com.fersaiyan.cyanbridge.shared.ui.onboarding.OnboardingFlowViewModel
import com.fersaiyan.cyanbridge.shared.ui.onboarding.OnboardingPermissionCard
import com.fersaiyan.cyanbridge.shared.ui.onboarding.OnboardingScreen
import com.fersaiyan.cyanbridge.shared.ui.onboarding.OnboardingStep
import com.fersaiyan.cyanbridge.shared.ui.onboarding.UsagePurposeScreen
import com.fersaiyan.cyanbridge.shared.ui.onboarding.UsageSharingDialog
import com.fersaiyan.cyanbridge.shared.ui.onboarding.WelcomeScreen
import com.fersaiyan.cyanbridge.shared.ui.onboarding.onboardingLabels
import com.fersaiyan.cyanbridge.shared.ui.onboarding.onboardingRamTexts
import com.fersaiyan.cyanbridge.shared.ui.onboarding.onboardingStepTexts
import com.fersaiyan.cyanbridge.shared.voiceprofile.IosVoiceEnrollmentScreen
import com.fersaiyan.cyanbridge.shared.voiceprofile.IosVoiceProfile
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.jetbrains.compose.resources.stringResource
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionRecordPermissionDenied
import platform.AVFAudio.AVAudioSessionRecordPermissionGranted
import platform.CoreBluetooth.CBManager
import platform.CoreBluetooth.CBManagerAuthorizationAllowedAlways
import platform.CoreBluetooth.CBManagerAuthorizationNotDetermined
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSURL
import platform.Speech.SFSpeechRecognizer
import platform.Speech.SFSpeechRecognizerAuthorizationStatus
import platform.UIKit.UIAccessibilityIsVoiceOverRunning
import platform.UIKit.UIAccessibilityVoiceOverStatusDidChangeNotification
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationOpenSettingsURLString
import kotlin.coroutines.resume

private const val GITHUB_REPOSITORY_URL = "https://github.com/FerSaiyan/Alternative-HeyCyan-App-and-SDK"

/** iOS asks for each permission once; after a refusal only the Settings app can change it. */
internal enum class IosPermissionState { NOT_ASKED, ALLOWED, DENIED }

/**
 * iOS setup, as Android's: the "Optional features" step points to the Plugins tab; microphone and speech recognition
 * are asked in one step, then the voice profile is recorded. The model step needs the on-device runtimes the Swift
 * host registers, the voice profile its LiteRT bridge (the speaker model).
 */
internal fun iosOnboardingFeatures() = OnboardingFeatures(
    localModels = LocalModelRegistry.bridge != null,
    voicePermissions = true,
    pluginsTab = !IOS_PLUGINS_COMING_SOON,
    voiceEnrollment = IosVoiceProfile.available,
)

internal fun iosOnboardingFlow() = OnboardingFlowViewModel(
    features = iosOnboardingFeatures(),
    screenReaderRunning = UIAccessibilityIsVoiceOverRunning(),
    deviceRamGb = IosDeviceCapability.ramGb,
)

/** Permission state read without prompting (prompts happen only from the setup buttons or in use). */
internal object IosOnboardingPermissions {
    fun bluetooth(): IosPermissionState = when (CBManager.authorization) {
        CBManagerAuthorizationAllowedAlways -> IosPermissionState.ALLOWED
        CBManagerAuthorizationNotDetermined -> IosPermissionState.NOT_ASKED
        else -> IosPermissionState.DENIED
    }

    /** Voice questions need both the microphone and speech recognition. */
    fun voice(): IosPermissionState {
        val microphone = AVAudioSession.sharedInstance().recordPermission
        val speech = SFSpeechRecognizer.authorizationStatus()
        return when {
            microphone == AVAudioSessionRecordPermissionGranted &&
                speech == SFSpeechRecognizerAuthorizationStatus.SFSpeechRecognizerAuthorizationStatusAuthorized ->
                IosPermissionState.ALLOWED
            microphone == AVAudioSessionRecordPermissionDenied ||
                speech == SFSpeechRecognizerAuthorizationStatus.SFSpeechRecognizerAuthorizationStatusDenied ||
                speech == SFSpeechRecognizerAuthorizationStatus.SFSpeechRecognizerAuthorizationStatusRestricted ->
                IosPermissionState.DENIED
            else -> IosPermissionState.NOT_ASKED
        }
    }

    suspend fun requestVoice() {
        if (!IosChatPlatform.requestMicrophonePermission()) return
        suspendCancellableCoroutine<Unit> { continuation ->
            SFSpeechRecognizer.requestAuthorization { _ -> if (continuation.isActive) continuation.resume(Unit) }
        }
    }

    fun openSettings() = openUrl(UIApplicationOpenSettingsURLString)

    fun openUrl(url: String) {
        val target = NSURL.URLWithString(url) ?: return
        UIApplication.sharedApplication.openURL(target, options = emptyMap<Any?, Any?>(), completionHandler = null)
    }
}

/**
 * Runs [onChange] when VoiceOver is turned on or off and whenever the app becomes active again
 * (after a permission alert, or back from Settings).
 */
@Composable
internal fun IosAccessibilityAndResumeEvents(onChange: () -> Unit) {
    val latest by rememberUpdatedState(onChange)
    DisposableEffect(Unit) {
        val center = NSNotificationCenter.defaultCenter
        val observers = listOf(UIAccessibilityVoiceOverStatusDidChangeNotification, UIApplicationDidBecomeActiveNotification)
            .map { name -> center.addObserverForName(name, `object` = null, queue = NSOperationQueue.mainQueue) { _ -> latest() } }
        onDispose { observers.forEach { center.removeObserver(it) } }
    }
}

/** The vision-assistance offer, the welcome card and the setup steps; nothing once setup is done. */
@Composable
internal fun IosOnboardingFlow(
    flow: OnboardingFlowViewModel,
    controller: IosAppController,
    /** Low vision turns on high contrast: the host reloads its appearance. */
    onPurposeAnswered: () -> Unit = {},
) {
    when (val screen = flow.screen) {
        is OnboardingScreen.VisionOffer -> UsagePurposeScreen(
            initialSelection = flow.purposeSelection,
            screenReaderDetected = UIAccessibilityIsVoiceOverRunning(),
            onConfirm = { purpose ->
                flow.answerPurpose(purpose)
                onPurposeAnswered()
            },
        )
        OnboardingScreen.Welcome -> {
            var askSharing by remember { mutableStateOf(false) }
            WelcomeScreen(
                languageOptions = IosAppLanguage.options,
                selectedLanguageId = IosAppLanguage.selectedId,
                languageSelectionComplete = true,
                onLanguageSelected = { option -> IosAppLanguage.select(option.id) },
                // Android's "About 2 minutes" (the default note).
                onStartSetup = { if (UsageAnalytics.shouldAsk) askSharing = true else flow.startSetup() },
            )
            if (askSharing) {
                UsageSharingDialog {
                    askSharing = false
                    flow.startSetup()
                }
            }
        }
        is OnboardingScreen.Step -> if (screen.step == OnboardingStep.VOICE_ENROLLMENT) {
            IosVoiceEnrollmentScreen(
                stepIndex = screen.index,
                stepCount = screen.count,
                onBack = flow::back,
                onNext = { flow.next() },
            )
        } else {
            IosOnboardingStep(flow, screen, controller)
        }
        OnboardingScreen.Done -> Unit
    }
}

@Composable
private fun IosOnboardingStep(flow: OnboardingFlowViewModel, screen: OnboardingScreen.Step, controller: IosAppController) {
    val scope = rememberCoroutineScope()
    var bluetooth by remember { mutableStateOf(IosOnboardingPermissions.bluetooth()) }
    var voice by remember { mutableStateOf(IosOnboardingPermissions.voice()) }
    val bluetoothOn by controller.bleManager.isBluetoothEnabled.collectAsState()
    LaunchedEffect(bluetoothOn) { bluetooth = IosOnboardingPermissions.bluetooth() }
    IosAccessibilityAndResumeEvents {
        bluetooth = IosOnboardingPermissions.bluetooth()
        voice = IosOnboardingPermissions.voice()
    }
    SystemBackHandler { flow.back() }

    val step = screen.step
    val isModelStep = step == OnboardingStep.LOCAL_MODEL
    val ramGb = IosDeviceCapability.ramGb
    val settingsLabel = stringResource(Res.string.onboarding_open_ios_settings)
    val permissionCards = when (step) {
        OnboardingStep.GLASSES_CONNECTION -> listOf(
            OnboardingPermissionCard(
                granted = bluetooth == IosPermissionState.ALLOWED,
                grantedText = stringResource(Res.string.onboarding_bluetooth_allowed),
                pendingText = stringResource(Res.string.onboarding_bluetooth_denied),
                buttonText = if (bluetooth == IosPermissionState.DENIED) settingsLabel
                else stringResource(Res.string.onboarding_allow_glasses_connection),
                onRequest = {
                    // Creating the Bluetooth manager is what makes iOS ask.
                    if (bluetooth == IosPermissionState.DENIED) IosOnboardingPermissions.openSettings()
                    else controller.bleManager.activate()
                },
            ),
        )
        OnboardingStep.VOICE_QUESTIONS -> listOf(
            OnboardingPermissionCard(
                granted = voice == IosPermissionState.ALLOWED,
                grantedText = stringResource(Res.string.onboarding_voice_allowed),
                pendingText = stringResource(Res.string.onboarding_voice_denied),
                buttonText = if (voice == IosPermissionState.DENIED) settingsLabel
                else stringResource(Res.string.onboarding_allow_voice),
                onRequest = {
                    if (voice == IosPermissionState.DENIED) {
                        IosOnboardingPermissions.openSettings()
                    } else {
                        scope.launch {
                            IosOnboardingPermissions.requestVoice()
                            voice = IosOnboardingPermissions.voice()
                        }
                    }
                },
            ),
        )
        else -> emptyList()
    }
    val choices = if (isModelStep) {
        flow.modelChoices + OnboardingChoice(
            id = OnboardingFlowViewModel.NO_MODEL_ID,
            title = stringResource(Res.string.onboarding_model_none_title),
            description = stringResource(Res.string.onboarding_model_none_desc),
        )
    } else {
        emptyList()
    }
    // "Optional features": the plugins the Plugins tab shows on this iPhone (SharedNativePlugins), one per line.
    // iOS has no AutoDiary, Auto Audio or Local Agent, which the shared step text names.
    val pluginNames = SharedNativePlugins.shown(SharedPluginsHooks.platform?.availablePluginIds.orEmpty())
        .map { id -> "• " + stringResource(SharedNativePlugins.name(id)) }
        .joinToString("\n")
    val isLast = screen.index == screen.count - 1

    val texts = onboardingStepTexts(step)
    val labels = onboardingLabels()
    val ram = onboardingRamTexts(ramGb)
    FeatureOnboardingScreen(
        title = texts.title,
        description = if (step == OnboardingStep.OPTIONAL_FEATURES) {
            stringResource(Res.string.i18n_onboarding_optional_features_desc, pluginNames)
        } else {
            texts.description
        },
        details = texts.details,
        showGlassesConnectionPermission = false,
        glassesConnectionPermissionGranted = bluetooth == IosPermissionState.ALLOWED,
        showStoragePermission = false,
        storagePermissionGranted = true,
        showOpenSourceContribution = step == OnboardingStep.FINISH,
        choices = choices,
        selectedChoiceId = flow.selectedModelId,
        backLabel = if (screen.index == 0) labels.skipAll else labels.back,
        nextLabel = if (isLast) labels.getStarted else labels.next,
        stepIndex = screen.index,
        hero = when (step) {
            OnboardingStep.GLASSES_CONNECTION -> RadarScene
            OnboardingStep.LOCAL_MODEL -> GpuScene
            OnboardingStep.VOICE_QUESTIONS -> null
            OnboardingStep.OPTIONAL_FEATURES -> FeaturesScene
            else -> DoneScene
        },
        stepCount = screen.count,
        // Gemma 4 E2B runs from 4 GB: only phones below that get a warning (as on Android).
        deviceCapabilitySummary = if (isModelStep) ram.summary else null,
        lowMemoryWarningTitle = if (isModelStep) ram.warningTitle else null,
        lowMemoryWarning = if (isModelStep) ram.warning else null,
        showBluetoothSkipWarning = flow.showBluetoothSkipWarning,
        bluetoothSkipWarningTitle = labels.bluetoothSkipTitle,
        bluetoothSkipWarningBody = labels.bluetoothSkipBody,
        bluetoothSkipConfirmLabel = labels.bluetoothSkipConfirm,
        bluetoothSkipCancelLabel = labels.bluetoothSkipCancel,
        findGlassesLabel = labels.findGlasses,
        permissionCards = permissionCards,
        showFindGlassesButton = step == OnboardingStep.GLASSES_CONNECTION && bluetooth == IosPermissionState.ALLOWED,
        icon = if (step == OnboardingStep.VOICE_QUESTIONS) AppIcon.Microphone else null,
        onRequestGlassesConnectionPermission = {},
        onRequestStoragePermission = {},
        onFindGlasses = controller::openDeviceBind,
        onOpenSourceRepository = { IosOnboardingPermissions.openUrl(GITHUB_REPOSITORY_URL) },
        onChoiceSelected = flow::selectModel,
        onConfirmBluetoothSkip = flow::confirmBluetoothSkip,
        onDismissBluetoothSkip = flow::dismissBluetoothSkip,
        onBack = { if (screen.index == 0) flow.skipAll() else flow.back() },
        onNext = {
            // Same as Android: the chosen starter downloads while setup continues. The assistant
            // mode is left unset, which is the custom AI provider (local model or Pro relay).
            val model = if (isModelStep) flow.modelToDownload else null
            if (model != null) {
                // Android requestDownloadNotificationsThen: notifications are asked where the download starts, so
                // setup can say when the model is ready; setup goes on whatever the answer.
                IosModelDownloadNotifications.requestThen {
                    IosLocalModels.downloadStarter(model)
                    flow.next(bluetoothAllowed = bluetooth == IosPermissionState.ALLOWED)
                }
            } else {
                if (isModelStep) IosLocalModels.cancelStarterDownload(flow::downloadToStop)
                flow.next(bluetoothAllowed = bluetooth == IosPermissionState.ALLOWED)
            }
        },
    )
}
