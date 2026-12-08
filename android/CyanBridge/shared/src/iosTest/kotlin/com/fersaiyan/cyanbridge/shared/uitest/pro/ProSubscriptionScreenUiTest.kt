package com.fersaiyan.cyanbridge.shared.uitest.pro

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.shared.billing.ProSubscriptionUiState
import com.fersaiyan.cyanbridge.shared.ui.pro.ProSubscriptionScreen
import com.fersaiyan.cyanbridge.shared.uitest.IosUiTestTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/** Port of app/src/androidTest/.../agent/ProSubscriptionScreenTest.kt. */
@OptIn(ExperimentalTestApi::class)
class ProSubscriptionScreenUiTest {
    @Test
    fun restoreButtonAppearsBeforeDonationAndRoutesAction() = runComposeUiTest {
        var restoreClicks = 0
        setContent {
            IosUiTestTheme {
                ProSubscriptionScreen(
                    state = ProSubscriptionUiState(webCheckoutAvailable = false),
                    restoreNotFoundEmail = null,
                    restoreLogsSending = false,
                    onPlanSelected = {},
                    onStartFreeTrial = {},
                    onSubscribeWithGooglePlay = {},
                    onSubscribeOnWebsite = {},
                    onCheckoutUnavailable = {},
                    onRestoreExistingSubscription = { restoreClicks++ },
                    onDismissRestoreNotFound = {},
                    onSendRestoreFailureLogs = {},
                    onDonate = {},
                    onCancelSubscription = {},
                    onBack = {},
                )
            }
        }

        onNodeWithTag("pro_subscription_list").performScrollToIndex(6)
        onNodeWithTag("restore_existing_pro")
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        runOnIdle { assertEquals(1, restoreClicks) }
    }

    @Test
    fun missingSubscriptionDialogCanSendLogsForManualReview() = runComposeUiTest {
        var sendLogClicks = 0
        setContent {
            IosUiTestTheme {
                ProSubscriptionScreen(
                    state = ProSubscriptionUiState(),
                    restoreNotFoundEmail = "subscriber@example.com",
                    restoreLogsSending = false,
                    onPlanSelected = {},
                    onStartFreeTrial = {},
                    onSubscribeWithGooglePlay = {},
                    onSubscribeOnWebsite = {},
                    onCheckoutUnavailable = {},
                    onRestoreExistingSubscription = {},
                    onDismissRestoreNotFound = {},
                    onSendRestoreFailureLogs = { sendLogClicks++ },
                    onDonate = {},
                    onCancelSubscription = {},
                    onBack = {},
                )
            }
        }

        onNodeWithText("Pro subscription not found").assertExists()
        onNodeWithText(
            "We couldn't find an active Pro subscription for subscriber@example.com. Check that you entered the same email used for your purchase, or send logs to the developer for manual review.",
        ).assertExists()
        onNodeWithText("Send logs to developer")
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        runOnIdle { assertEquals(1, sendLogClicks) }
    }
}
