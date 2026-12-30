package com.fersaiyan.cyanbridge.ui

import com.fersaiyan.cyanbridge.analytics.AnalyticsClient
import com.fersaiyan.cyanbridge.shared.analytics.UsageAnalytics
import com.fersaiyan.cyanbridge.shared.ui.onboarding.OnboardingFlowViewModel
import com.fersaiyan.cyanbridge.shared.ui.onboarding.UsageSharingDialog
import com.fersaiyan.cyanbridge.ui.nav.AppRoute
import com.fersaiyan.cyanbridge.ui.nav.NavScreen
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.fersaiyan.cyanbridge.MainActivity
import com.fersaiyan.cyanbridge.shared.accessibility.AccessibleMode
import com.fersaiyan.cyanbridge.shared.accessibility.UsagePurpose
import com.fersaiyan.cyanbridge.shared.accessibility.UsagePurposePreferences
import com.fersaiyan.cyanbridge.shared.accessibility.VisionAssistancePreferences
import com.fersaiyan.cyanbridge.shared.ui.onboarding.OnboardingLanguageOption
import com.fersaiyan.cyanbridge.shared.ui.onboarding.UsagePurposeScreen
import com.fersaiyan.cyanbridge.shared.ui.onboarding.WelcomeScreen
import com.fersaiyan.cyanbridge.ui.accessibility.ScreenReaderDetector
import com.fersaiyan.cyanbridge.ui.accessibility.visionAssistancePreferences
import com.fersaiyan.cyanbridge.ui.localization.AppLanguage
import com.fersaiyan.cyanbridge.ui.localization.AppLanguagePreferences

class WelcomeDestination : NavScreen() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val visionPreferences = visionAssistancePreferences()
        val screenReaderRunning = ScreenReaderDetector.isRunning(this)
        val setupCompleted = isOnboardingCompleted(this)
        // "How will you use CyanBridge?": everyone during setup; afterwards only when a screen reader came on.
        val askPurpose = UsagePurposePreferences.shouldAsk(visionPreferences, setupCompleted, screenReaderRunning)
        val initialPurpose = UsagePurposePreferences.initialSelection(visionPreferences, screenReaderRunning)

        if (setupCompleted) {
            if (askPurpose) {
                showPurposeQuestion(initialPurpose, screenReaderRunning)
            } else {
                startActivity(Intent(this, MainActivity::class.java))
                finish()
            }
            return
        }

        var showVisionStep by mutableStateOf(askPurpose)
        var askSharing by mutableStateOf(false)
        // The purpose question counts as shown; its answer is never recorded.
        UsageAnalytics.setupStep(if (askPurpose) OnboardingFlowViewModel.PURPOSE else OnboardingFlowViewModel.WELCOME)
        val storedLanguage = AppLanguagePreferences.selected(this)
        var selectedLanguageId by mutableStateOf(storedLanguage.name)
        var languageSelectionComplete by mutableStateOf(true)
        val languageOptions = AppLanguage.entries.map { language ->
            OnboardingLanguageOption(
                id = language.name,
                label = language.displayName(this),
            )
        }
        setContent {
            if (showVisionStep) {
                UsagePurposeScreen(
                    initialSelection = initialPurpose,
                    screenReaderDetected = screenReaderRunning,
                    onConfirm = { purpose ->
                        AccessibleMode.choosePurpose(purpose)
                        showVisionStep = false
                        UsageAnalytics.setupStep(OnboardingFlowViewModel.WELCOME)
                    },
                )
            } else WelcomeScreen(
                languageOptions = languageOptions,
                selectedLanguageId = selectedLanguageId,
                languageSelectionComplete = languageSelectionComplete,
                onLanguageSelected = { option ->
                    val language = AppLanguage.fromStored(option.id)
                    AppLanguagePreferences.select(this, language)
                    selectedLanguageId = language.name
                    languageSelectionComplete = true
                },
                onStartSetup = {
                    if (!AppLanguagePreferences.hasUserSelectedLanguage(this)) {
                        AppLanguagePreferences.select(this, AppLanguage.fromStored(selectedLanguageId))
                    }
                    if (UsageAnalytics.shouldAsk) askSharing = true else openSetup()
                },
            )
            if (askSharing) {
                UsageSharingDialog {
                    askSharing = false
                    AnalyticsClient.recordDailyHeartbeat(this)
                    openSetup()
                }
            }
        }
    }

    private fun openSetup() {
        startActivity(AppRoute.BATTERY_GUIDE.intent(this))
        finish()
    }

    /** A screen reader was turned on after setup and the question was never answered: ask it once. */
    private fun showPurposeQuestion(initialPurpose: UsagePurpose?, screenReaderRunning: Boolean) {
        setContent {
            UsagePurposeScreen(
                initialSelection = initialPurpose ?: UsagePurpose.BLIND,
                screenReaderDetected = screenReaderRunning,
                onConfirm = { purpose ->
                    AccessibleMode.choosePurpose(purpose)
                    startActivity(Intent(this, MainActivity::class.java))
                    finish()
                },
            )
        }
    }

    companion object {
        /**
         * Whether the launcher shows this screen first: setup is not finished, or a screen reader
         * was turned on since (vision assistance is offered once).
         */
        fun isNeeded(context: Context): Boolean =
            !isOnboardingCompleted(context) || VisionAssistancePreferences.shouldOffer(
                context.visionAssistancePreferences(),
                screenReaderRunning = ScreenReaderDetector.isRunning(context),
            )

        private fun isOnboardingCompleted(context: Context): Boolean {
            val prefs = context.getSharedPreferences("cyanbridge_prefs", Context.MODE_PRIVATE)
            return prefs.getBoolean("onboarding_completed", false)
        }
    }
}
