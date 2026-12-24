package com.fersaiyan.cyanbridge.agent

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.shared.customization.CustomizationPhase
import com.fersaiyan.cyanbridge.shared.customization.GlassesCustomizationActions
import com.fersaiyan.cyanbridge.shared.customization.GlassesCustomizationUiState
import com.fersaiyan.cyanbridge.shared.ui.pro.GlassesCustomizationCard
import com.fersaiyan.cyanbridge.ui.theme.CyanBridgeTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.lang.reflect.Proxy

/** The risk popup over the real customization card (when it opens is covered by GlassesCustomizationViewModelTest). */
class CustomFirmwareRiskDialogTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun thePopupStatesTheRisksAndBothAnswersReachTheRequest() {
        val calls = mutableListOf<String>()
        var accepted = ""
        val actions = Proxy.newProxyInstance(
            GlassesCustomizationActions::class.java.classLoader, arrayOf(GlassesCustomizationActions::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "equals" -> proxy === args[0]
                "hashCode" -> 0
                else -> { calls += method.name; args?.firstOrNull()?.let { accepted = it as String }; null }
            }
        } as GlassesCustomizationActions
        var state by mutableStateOf(GlassesCustomizationUiState(expanded = true, phase = CustomizationPhase.READY))
        composeRule.setContent { CyanBridgeTheme { GlassesCustomizationCard(state, actions) } }
        composeRule.onNodeWithTag("customization_risk_text").assertDoesNotExist()

        state = state.copy(riskNotice = true)
        composeRule.onNodeWithTag("customization_risk_text")
            .assertTextContains("By downloading and installing it, you agree to these risks.", substring = true)
        composeRule.onNodeWithText("Cancel").assertHeightIsAtLeast(48.dp).performClick()
        composeRule.onNodeWithText("I agree, send request").assertHeightIsAtLeast(48.dp).performClick()
        composeRule.runOnIdle {
            assertEquals(listOf("dismissRisk", "acceptRisk"), calls)
            assertTrue(accepted, accepted.startsWith("Experimental firmware\nCustom firmware is still experimental."))
            assertTrue(accepted, accepted.endsWith("you agree to these risks."))
        }
    }
}
