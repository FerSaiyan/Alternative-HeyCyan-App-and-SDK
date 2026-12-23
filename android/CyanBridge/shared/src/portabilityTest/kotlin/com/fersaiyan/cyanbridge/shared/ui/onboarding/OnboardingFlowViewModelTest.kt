package com.fersaiyan.cyanbridge.shared.ui.onboarding

import com.fersaiyan.cyanbridge.shared.accessibility.UsagePurpose
import com.fersaiyan.cyanbridge.shared.accessibility.UsagePurposePreferences
import com.fersaiyan.cyanbridge.shared.accessibility.VisionAssistanceChoice
import com.fersaiyan.cyanbridge.shared.accessibility.VisionAssistancePreferences
import com.fersaiyan.cyanbridge.shared.platform.createPlatformPreferences
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.ui.onboarding.OnboardingStep.FINISH
import com.fersaiyan.cyanbridge.shared.ui.onboarding.OnboardingStep.GLASSES_CONNECTION
import com.fersaiyan.cyanbridge.shared.ui.onboarding.OnboardingStep.LOCAL_MODEL
import com.fersaiyan.cyanbridge.shared.ui.onboarding.OnboardingStep.OPTIONAL_FEATURES
import com.fersaiyan.cyanbridge.shared.ui.onboarding.OnboardingStep.VOICE_ENROLLMENT
import com.fersaiyan.cyanbridge.shared.ui.onboarding.OnboardingStep.VOICE_QUESTIONS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OnboardingFlowViewModelTest {
    private val ios = OnboardingFeatures(localModels = true, voicePermissions = true, pluginsTab = false, voiceEnrollment = false)

    private class Stores(name: String) {
        val main = createPlatformPreferences("onboarding_test_main_$name").also { it.clear() }
        val iosOnboarding = createPlatformPreferences("onboarding_test_ios_$name").also { it.clear() }
        val vision = createPlatformPreferences("onboarding_test_vision_$name").also { it.clear() }
    }

    private fun flow(stores: Stores, screenReader: Boolean = false, features: OnboardingFeatures = ios) =
        OnboardingFlowViewModel(features, screenReader, 8.0, stores.main, stores.iosOnboarding, stores.vision)

    @Test
    fun stepsPerPlatform() {
        val cases = listOf(
            ios to listOf(GLASSES_CONNECTION, LOCAL_MODEL, VOICE_QUESTIONS, FINISH),
            ios.copy(localModels = false) to listOf(GLASSES_CONNECTION, VOICE_QUESTIONS, FINISH),
            // iOS with the LiteRT bridge (speaker model): the voice profile follows the voice permissions.
            ios.copy(voiceEnrollment = true) to listOf(GLASSES_CONNECTION, LOCAL_MODEL, VOICE_QUESTIONS, VOICE_ENROLLMENT, FINISH),
            // Android's OnboardingFeatureDestination order.
            OnboardingFeatures(localModels = true, voicePermissions = false, pluginsTab = true, voiceEnrollment = true) to
                listOf(GLASSES_CONNECTION, LOCAL_MODEL, OPTIONAL_FEATURES, VOICE_ENROLLMENT, FINISH),
        )
        cases.forEach { (features, steps) -> assertEquals(steps, onboardingSteps(features), features.toString()) }
    }

    @Test
    fun completionFlags() {
        // (onboarding_completed, legacy iOS welcome_done) -> first screen. A fresh setup asks
        // "How will you use CyanBridge?" first, also without a screen reader.
        val cases = listOf(
            Triple(false, false, OnboardingScreen.VisionOffer(duringSetup = true)),
            Triple(true, false, OnboardingScreen.Done),
            Triple(false, true, OnboardingScreen.Done),
        )
        cases.forEachIndexed { index, (completed, welcomeDone, expected) ->
            val stores = Stores("flags$index")
            if (completed) AppPrefs.Main.onboardingCompleted.write(stores.main, true)
            if (welcomeDone) AppPrefs.IosOnboarding.welcomeDone.write(stores.iosOnboarding, true)
            assertEquals(expected, flow(stores).screen, "completed=$completed welcome_done=$welcomeDone")
        }

        val walked = Stores("walk")
        flow(walked).run {
            answerPurpose(UsagePurpose.STANDARD)
            assertEquals(OnboardingScreen.Welcome, screen)
            startSetup()
            next(bluetoothAllowed = false)
            assertTrue(showBluetoothSkipWarning)
            confirmBluetoothSkip()
            repeat(steps.size - 1) { next() }
            assertEquals(OnboardingScreen.Done, screen)
        }
        assertTrue(AppPrefs.Main.onboardingCompleted.read(walked.main))

        val skipped = Stores("skip")
        flow(skipped).run { answerPurpose(UsagePurpose.NOT_SAID); startSetup(); skipAll() }
        assertTrue(AppPrefs.Main.onboardingCompleted.read(skipped.main))
    }

    @Test
    fun choosingNoModelStopsOnlyADownloadThatSetupStarted() {
        val flow = flow(Stores("no_model"))
        val started = flow.modelToDownload
        assertEquals(null, flow.downloadToStop(started), "the chosen model keeps downloading")

        flow.selectModel(OnboardingFlowViewModel.NO_MODEL_ID)
        assertEquals(null, flow.modelToDownload)
        assertTrue(started != null)
        assertEquals(started, flow.downloadToStop(started))
        assertEquals(null, flow.downloadToStop(null), "nothing is downloading")
        assertEquals(null, flow.downloadToStop("a-model-from-settings"))
    }

    @Test
    fun purposeQuestionComesFirstForEveryoneAndStoresTheAnswer() {
        val sighted = Stores("purpose_sighted")
        flow(sighted, screenReader = false).run {
            assertEquals(OnboardingScreen.VisionOffer(duringSetup = true), screen)
            assertEquals(null, purposeSelection, "nothing is chosen for a sighted user")
            answerPurpose(UsagePurpose.LOW_VISION)
            assertEquals(OnboardingScreen.Welcome, screen)
        }
        assertEquals(UsagePurpose.LOW_VISION, UsagePurposePreferences.purpose(sighted.vision))
        assertTrue(VisionAssistancePreferences.isEnabled(sighted.vision))
        // Answered once: a new launch goes straight to the welcome card.
        assertEquals(OnboardingScreen.Welcome, flow(sighted).screen)

        val blind = Stores("purpose_blind")
        flow(blind, screenReader = true).run {
            assertEquals(UsagePurpose.BLIND, purposeSelection, "a screen reader preselects blind; the user still confirms")
            answerPurpose(UsagePurpose.STANDARD)
        }
        assertEquals(VisionAssistanceChoice.DISABLED, VisionAssistancePreferences.choice(blind.vision))
    }

    @Test
    fun visionOfferBeforeSetupAndOnceWhenTheScreenReaderComesOnLater() {
        val fresh = Stores("vision_fresh")
        flow(fresh, screenReader = true).run {
            assertEquals(OnboardingScreen.VisionOffer(duringSetup = true), screen)
            answerVisionAssistance(enabled = true)
            assertEquals(OnboardingScreen.Welcome, screen)
        }

        val upgraded = Stores("vision_later")
        AppPrefs.IosOnboarding.welcomeDone.write(upgraded.iosOnboarding, true)
        flow(upgraded).run {
            assertEquals(OnboardingScreen.Done, screen)
            onScreenReaderChanged(running = true)
            assertEquals(OnboardingScreen.VisionOffer(duringSetup = false), screen)
            answerVisionAssistance(enabled = false)
            onScreenReaderChanged(running = true)
            assertEquals(OnboardingScreen.Done, screen)
        }
    }
}
