package com.fersaiyan.cyanbridge.ui

import com.fersaiyan.cyanbridge.shared.analytics.UsageAnalytics
import com.fersaiyan.cyanbridge.shared.ui.ascii.RadarScene
import com.fersaiyan.cyanbridge.shared.ui.ascii.GpuScene
import com.fersaiyan.cyanbridge.shared.ui.ascii.FeaturesScene
import com.fersaiyan.cyanbridge.shared.ui.ascii.DoneScene
import com.fersaiyan.cyanbridge.ui.nav.NavScreen
import com.fersaiyan.cyanbridge.ui.nav.AppRoute
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.fersaiyan.cyanbridge.MainActivity
import com.fersaiyan.cyanbridge.shared.ui.onboarding.OnboardingStep
import com.fersaiyan.cyanbridge.shared.ui.onboarding.onboardingLabels
import com.fersaiyan.cyanbridge.shared.ui.onboarding.onboardingRamTexts
import com.fersaiyan.cyanbridge.shared.ui.onboarding.onboardingStepTexts
import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogRepository
import com.fersaiyan.cyanbridge.localmodels.device.DeviceCapabilityService
import com.fersaiyan.cyanbridge.localmodels.download.ModelDownloadForegroundService
import com.fersaiyan.cyanbridge.localmodels.download.StarterModelDownload
import com.fersaiyan.cyanbridge.localmodels.readiness.PhoneSpeedEstimates
import com.fersaiyan.cyanbridge.localmodels.storage.LocalModelStorageRepository
import com.fersaiyan.cyanbridge.shared.localmodels.ModelExpectation
import com.fersaiyan.cyanbridge.shared.ui.localmodels.ModelExpectationDialog
import com.fersaiyan.cyanbridge.shared.ui.localmodels.SpeedWarningDialog
import com.fersaiyan.cyanbridge.localmodels.readiness.WeakPhoneNotice
import com.fersaiyan.cyanbridge.shared.localmodels.SpeedWarning
import com.fersaiyan.cyanbridge.shared.localmodels.WeakPhoneChoice
import com.fersaiyan.cyanbridge.shared.localmodels.WeakPhoneChoiceSource
import com.fersaiyan.cyanbridge.shared.ui.onboarding.FeatureOnboardingScreen
import com.fersaiyan.cyanbridge.shared.ui.onboarding.OnboardingChoice
import com.fersaiyan.cyanbridge.shared.ui.onboarding.starterModelChoices
import com.fersaiyan.cyanbridge.ui.voiceprofile.VoiceEnrollmentDestination
import com.hjq.permissions.OnPermissionCallback

class OnboardingFeatureDestination : NavScreen() {

    private var featureIndex = 0
    private var glassesConnectionPermissionGranted by mutableStateOf(false)
    private var selectedModelId by mutableStateOf<String?>(null)
    private var modelChoices = emptyList<OnboardingChoice>()
    private var deviceRamGb = 0.0
    private var showBluetoothSkipWarning by mutableStateOf(false)
    /** "What to expect on this phone", shown before the chosen model downloads. */
    private var pendingExpectation by mutableStateOf<ModelExpectation?>(null)
    /** Instead of it, on a phone too slow for the model (SpeedWarning): free cloud AI first, or on-phone AI only. */
    private var pendingSpeedWarning by mutableStateOf<ModelExpectation?>(null)



    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        featureIndex = intent.getIntExtra(EXTRA_FEATURE_INDEX, 0)
        val ramGb = DeviceCapabilityService.ramTierGb(this)
        deviceRamGb = ramGb
        val recommended = LocalModelCatalogRepository.recommendedStarterForRam(ramGb)
        val storedModelId = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ONBOARDING_MODEL_ID, null)
        selectedModelId = LocalModelCatalogRepository.findById(storedModelId)
            ?.takeIf { it.enabled && !it.comingSoon && ramGb >= it.minRamGb }
            ?.id
            ?: recommended?.id
        modelChoices = starterModelChoices(ramGb)
        // The website's phone-speed table, fetched while the person reads the model step (daily at most).
        if (featureIndex == LOCAL_MODEL_FEATURE_INDEX) PhoneSpeedEstimates.refreshIfDue(this)
        setupFeatureScreen()
    }

    override fun onResume() {
        super.onResume()
        glassesConnectionPermissionGranted = hasBluetooth(this)
    }

    private fun setupFeatureScreen() {
        if (featureIndex == VOICE_ENROLLMENT_STEP_INDEX) {
            goToFeature(featureIndex)
            return
        }
        val step = featureForStep(featureIndex) ?: run {
            finishOnboarding()
            return
        }

        glassesConnectionPermissionGranted = hasBluetooth(this)
        UsageAnalytics.setupStep(step.name)
        setContent {
            // The shared texts: the iOS setup shows the same ones.
            val texts = onboardingStepTexts(step)
            val labels = onboardingLabels()
            val ram = onboardingRamTexts(deviceRamGb)
            val isModelStep = featureIndex == LOCAL_MODEL_FEATURE_INDEX
            FeatureOnboardingScreen(
                title = texts.title,
                description = texts.description,
                details = texts.details,
                showGlassesConnectionPermission = featureIndex == GLASSES_CONNECTION_FEATURE_INDEX,
                glassesConnectionPermissionGranted = glassesConnectionPermissionGranted,
                // CyanBridge uses app-private storage, MediaStore and SAF; All Files Access is not requested.
                showStoragePermission = false,
                storagePermissionGranted = true,
                showOpenSourceContribution = featureIndex == OPEN_SOURCE_FEATURE_INDEX,
                choices = if (featureIndex == LOCAL_MODEL_FEATURE_INDEX) modelChoices else emptyList(),
                selectedChoiceId = selectedModelId,
                stepIndex = featureIndex,
                stepCount = STEP_COUNT,
                hero = when (featureIndex) {
                    GLASSES_CONNECTION_FEATURE_INDEX -> RadarScene
                    LOCAL_MODEL_FEATURE_INDEX -> GpuScene
                    OPEN_SOURCE_FEATURE_INDEX -> DoneScene
                    else -> FeaturesScene
                },
                deviceCapabilitySummary = if (isModelStep) ram.summary else null,
                // Gemma 4 E2B runs from 4 GB: only phones below that get a warning (slow phones get the weak-phone
                // screen after the speed probe instead).
                lowMemoryWarningTitle = if (isModelStep) ram.warningTitle else null,
                lowMemoryWarning = if (isModelStep) ram.warning else null,
                showBluetoothSkipWarning = showBluetoothSkipWarning,
                bluetoothSkipWarningTitle = labels.bluetoothSkipTitle,
                bluetoothSkipWarningBody = labels.bluetoothSkipBody,
                bluetoothSkipConfirmLabel = labels.bluetoothSkipConfirm,
                bluetoothSkipCancelLabel = labels.bluetoothSkipCancel,
                findGlassesLabel = labels.findGlasses,
                backLabel = if (featureIndex == 0) labels.skipAll else labels.back,
                nextLabel = if (featureIndex == LAST_STEP_INDEX) labels.getStarted else labels.next,
                onRequestGlassesConnectionPermission = {
                    requestBluetoothPermission(activity, OnPermissionCallback { _, allGranted ->
                        glassesConnectionPermissionGranted = allGranted && hasBluetooth(this)
                        if (glassesConnectionPermissionGranted) openRealGlassesScanner()
                    })
                },
                onFindGlasses = ::openRealGlassesScanner,
                onRequestStoragePermission = {},
                onOpenSourceRepository = {
                    runCatching {
                        startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(GITHUB_REPOSITORY_URL)))
                    }
                },
                onChoiceSelected = { modelId ->
                    selectedModelId = modelId
                    getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .edit()
                        .putString(KEY_ONBOARDING_MODEL_ID, modelId)
                        .apply()
                },
                onConfirmBluetoothSkip = {
                    showBluetoothSkipWarning = false
                    goToFeature(featureIndex + 1)
                },
                onDismissBluetoothSkip = { showBluetoothSkipWarning = false },
                onBack = {
                    if (featureIndex == 0) skipAllOnboarding() else goToFeature(featureIndex - 1)
                },
                onNext = {
                    if (featureIndex == GLASSES_CONNECTION_FEATURE_INDEX && !glassesConnectionPermissionGranted) {
                        showBluetoothSkipWarning = true
                    } else {
                        if (featureIndex == LOCAL_MODEL_FEATURE_INDEX) {
                            val expectation = selectedModelExpectation()
                            when {
                                SpeedWarning.shouldWarn(expectation, WeakPhoneNotice.choice(this)) -> pendingSpeedWarning = expectation
                                expectation != null -> pendingExpectation = expectation
                                else -> downloadAndContinue()
                            }
                        } else if (featureIndex == LAST_STEP_INDEX) {
                            finishOnboarding()
                        } else {
                            goToFeature(featureIndex + 1)
                        }
                    }
                },
            )
            pendingExpectation?.let { expectation ->
                ModelExpectationDialog(
                    expectation = expectation,
                    onConfirm = {
                        pendingExpectation = null
                        downloadAndContinue()
                    },
                    onDismiss = { pendingExpectation = null },
                )
            }
            pendingSpeedWarning?.let { expectation ->
                // The weak-phone screen's answer (source ONBOARDING defers like its popup), so it does not ask again
                // after the download; the download goes ahead either way. Closed without an answer: nothing stored.
                val choose = { choice: WeakPhoneChoice ->
                    pendingSpeedWarning = null
                    WeakPhoneNotice.setChoice(this, choice, WeakPhoneChoiceSource.ONBOARDING)
                    downloadAndContinue()
                }
                SpeedWarningDialog(
                    expectation = expectation,
                    onCloudFirst = { choose(WeakPhoneChoice.CLOUD) },
                    onLocalOnly = { choose(WeakPhoneChoice.LOCAL) },
                    onDismiss = { pendingSpeedWarning = null },
                )
            }
        }
    }

    private fun goToFeature(index: Int) {
        startActivity(
            if (index == VOICE_ENROLLMENT_STEP_INDEX) {
                VoiceEnrollmentDestination.onboardingIntent(this, index, STEP_COUNT)
            } else {
                stepIntent(this, index)
            },
        )
        finish()
    }

    private fun openRealGlassesScanner() {
        startActivity(AppRoute.DEVICE_BIND.intent(this))
    }

    private fun finishOnboarding() {
        UsageAnalytics.setupFinished()
        getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean("onboarding_completed", true)
            .apply()

        startActivity(Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        })
        finish()
    }

    private fun skipAllOnboarding() {
        UsageAnalytics.setupSkipped(featureForStep(featureIndex)?.name.orEmpty())
        getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean("onboarding_completed", true)
            .apply()

        startActivity(Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        })
        finish()
    }

    private var notificationRequestInFlight = false

    /**
     * The model keeps downloading (and is then prepared for this phone) after onboarding moves on, in a foreground
     * service. Android 13+ only shows its progress notification with the notification permission, so ask here, where
     * the download starts; onboarding continues whatever the answer.
     */
    private fun requestDownloadNotificationsThen(next: () -> Unit) {
        if (hasNotificationPermission(this) || LocalModelCatalogRepository.findById(selectedModelId) == null) {
            next()
            return
        }
        if (notificationRequestInFlight) return
        notificationRequestInFlight = true
        requestNotificationPermission(activity, object : OnPermissionCallback {
            override fun onGranted(permissions: MutableList<String>, all: Boolean) {
                notificationRequestInFlight = false
                next()
            }

            override fun onDenied(permissions: MutableList<String>, never: Boolean) {
                notificationRequestInFlight = false
                next()
            }
        })
    }

    private fun downloadAndContinue() {
        requestDownloadNotificationsThen {
            startSelectedModelDownload()
            goToFeature(featureIndex + 1)
        }
    }

    /** The popup's content for the chosen model; null when it is installed already, downloading, or no model was chosen. */
    private fun selectedModelExpectation(): ModelExpectation? {
        val entry = LocalModelCatalogRepository.findById(selectedModelId) ?: return null
        if (LocalModelStorageRepository.findByCatalogId(this, entry.id) != null) return null
        if (ModelDownloadForegroundService.isDownloading && ModelDownloadForegroundService.downloadingModelId == entry.id) return null
        return runCatching { PhoneSpeedEstimates.expectation(this, listOf(entry.id)) }.getOrNull()
    }

    private fun startSelectedModelDownload() {
        val entry = LocalModelCatalogRepository.findById(selectedModelId) ?: return
        StarterModelDownload.start(this, entry)
    }

    companion object {
        private const val EXTRA_FEATURE_INDEX = "feature_index"
        private const val PREFS = "cyanbridge_prefs"
        private const val KEY_ONBOARDING_MODEL_ID = "onboarding_model_id"
        private const val GLASSES_CONNECTION_FEATURE_INDEX = 0
        private const val LOCAL_MODEL_FEATURE_INDEX = 1
        // Steps are FEATURES plus the voice-enrollment step, hosted by VoiceEnrollmentDestination.
        private const val VOICE_ENROLLMENT_STEP_INDEX = 3
        private const val OPEN_SOURCE_FEATURE_INDEX = 4
        private const val GITHUB_REPOSITORY_URL = "https://github.com/FerSaiyan/Alternative-HeyCyan-App-and-SDK"

        /** The steps before and after voice enrollment (hosted by VoiceEnrollmentDestination), in order. */
        private val FEATURES = listOf(
            OnboardingStep.GLASSES_CONNECTION,
            OnboardingStep.LOCAL_MODEL,
            OnboardingStep.OPTIONAL_FEATURES,
            OnboardingStep.FINISH,
        )

        private val STEP_COUNT get() = FEATURES.size + 1
        private val LAST_STEP_INDEX get() = STEP_COUNT - 1

        private fun featureForStep(step: Int): OnboardingStep? = when {
            step < VOICE_ENROLLMENT_STEP_INDEX -> FEATURES.getOrNull(step)
            step == VOICE_ENROLLMENT_STEP_INDEX -> null
            else -> FEATURES.getOrNull(step - 1)
        }

        fun stepIntent(context: Context, index: Int): Intent =
            AppRoute.ONBOARDING_FEATURE.intent(context).putExtra(EXTRA_FEATURE_INDEX, index)

        fun launchIfNeeded(activity: AppCompatActivity) {
            val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (prefs.getBoolean("onboarding_completed", false)) return
            activity.startActivity(AppRoute.ONBOARDING_FEATURE.intent(activity))
        }
    }
}
