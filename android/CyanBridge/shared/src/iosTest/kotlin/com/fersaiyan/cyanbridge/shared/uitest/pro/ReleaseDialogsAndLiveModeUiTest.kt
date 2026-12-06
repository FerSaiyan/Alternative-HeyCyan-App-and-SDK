package com.fersaiyan.cyanbridge.shared.uitest.pro

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.runComposeUiTest
import com.fersaiyan.cyanbridge.shared.billing.ProSubscriptionSettingsUiState
import com.fersaiyan.cyanbridge.shared.ui.pro.ProSubscriptionSettingsScreen
import com.fersaiyan.cyanbridge.shared.uitest.IosUiTestTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Port of app/src/androidTest/.../agent/ReleaseDialogsAndLiveModeTest.kt.
 *
 * Only proSettingsOffersTheLiveModeAndTheNonLiveModel is ported (2.6.0). The other two methods test
 * composables that exist only in the Android app module, so there is nothing to run on iOS:
 * - officialAppWarningOffersSafeAndExplicitSyncActions: app/.../ui/OfficialHeyCyanWarningDialog.kt
 *   (warns about the official HeyCyan Android app; opens Android App info).
 * - emailVerificationAcceptsAndSubmitsSixDigits: app/.../agent/EmailVerificationCodeDialog.kt.
 */
@OptIn(ExperimentalTestApi::class)
class ReleaseDialogsAndLiveModeUiTest {
    @Test
    fun proSettingsOffersTheLiveModeAndTheNonLiveModel() = runComposeUiTest {
        var pickedLiveMode = ""
        var pickedModel = ""
        setContent {
            IosUiTestTheme {
                ProSubscriptionSettingsScreen(
                    state = ProSubscriptionSettingsUiState(
                        modelOptions = listOf("Cheap models router (1x)", "DeepSeek V4 Flash (1x) (slower)"),
                        requestsModel = "Cheap models router (1x)",
                        liveModeOptions = listOf("Gemini Live Economy · 7×", "Gemini Live Private · 9×"),
                        liveMode = "Gemini Live Economy · 7×",
                        modelPickerNote = "Models marked (slower) can't hear audio directly.",
                    ),
                    onRefreshPlan = {},
                    onChangePlan = {},
                    onCancelSubscription = {},
                    onRefreshAccount = {},
                    onRefreshQuota = {},
                    onRefreshModels = {},
                    onJoinBeta = {},
                    onStartGeminiLive = {},
                    onCloudSyncChange = {},
                    onPrioritySupportChange = {},
                    onPluginRewardsChange = {},
                    onEarlyAccessDevicesChange = {},
                    onBackupFrequencyChange = {},
                    onSupportChannelChange = {},
                    onRequestsModelChange = { pickedModel = it },
                    onLiveModeChange = { pickedLiveMode = it },
                    onSystemPromptChange = {},
                    onResetSystemPrompt = {},
                    onBack = {},
                )
            }
        }

        onNodeWithTag("pro_settings_list").performScrollToIndex(2)
        onNodeWithText("Models marked (slower) can't hear audio directly.").assertExists()
        onNodeWithText("Live mode: Gemini Live Economy · 7×").performClick()
        onNodeWithText("Gemini Live Private · 9×").assertExists().performClick()
        runOnIdle { assertEquals("Gemini Live Private · 9×", pickedLiveMode) }

        onNodeWithText("Non-live model: Cheap models router (1x)").performClick()
        onNodeWithText("DeepSeek V4 Flash (1x) (slower)").assertExists().performClick()
        runOnIdle { assertEquals("DeepSeek V4 Flash (1x) (slower)", pickedModel) }
    }
}
