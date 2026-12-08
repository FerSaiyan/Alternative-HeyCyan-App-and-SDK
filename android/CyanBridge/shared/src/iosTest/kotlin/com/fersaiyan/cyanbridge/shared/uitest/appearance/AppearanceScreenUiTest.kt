package com.fersaiyan.cyanbridge.shared.uitest.appearance

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import com.fersaiyan.cyanbridge.shared.appearance.AppearanceSettings
import com.fersaiyan.cyanbridge.shared.ui.appearance.AppearanceScreen
import com.fersaiyan.cyanbridge.shared.ui.theme.CyanBridgeMaterialTheme
import com.fersaiyan.cyanbridge.shared.uitest.useEnglishUi
import kotlin.test.Test

/** Port of app/src/androidTest/.../ui/appearance/AppearanceScreenTest.kt. */
@OptIn(ExperimentalTestApi::class)
class AppearanceScreenUiTest {
    @Test
    fun exposesNamedAccentChoicesAndSelectionState() = runComposeUiTest {
        var settings by mutableStateOf(AppearanceSettings())
        setContent {
            // Android themes with CyanBridgeTheme(settings); the iOS host passes the settings to
            // CyanBridgeMaterialTheme the same way (IosUiTestTheme has no settings parameter).
            useEnglishUi()
            CyanBridgeMaterialTheme(settings) {
                AppearanceScreen(
                    settings = settings,
                    dynamicColorAvailable = true,
                    onSettingsChange = { settings = it },
                    onReset = { settings = AppearanceSettings() },
                    onBack = {},
                )
            }
        }

        onNodeWithText("Cyan").assertExists()
        onNodeWithText("Rose").performClick()
        onNodeWithText("Rose").assertIsSelected()
        onNodeWithContentDescription("Back").assertExists()
    }
}
