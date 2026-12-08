package com.fersaiyan.cyanbridge.shared.uitest.onboarding

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import com.fersaiyan.cyanbridge.shared.ui.onboarding.OnboardingLanguageOption
import com.fersaiyan.cyanbridge.shared.ui.onboarding.WelcomeScreen
import com.fersaiyan.cyanbridge.shared.uitest.IosUiTestTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/** Port of app/src/androidTest/.../ui/onboarding/WelcomeScreenTest.kt. */
@OptIn(ExperimentalTestApi::class)
class WelcomeScreenUiTest {
    @Test
    fun setupRequiresAnExplicitLanguageChoice() = runComposeUiTest {
        var selectedLanguage: String? = null
        setContent {
            IosUiTestTheme {
                WelcomeScreen(
                    languageOptions = listOf(
                        OnboardingLanguageOption("ENGLISH", "English"),
                        OnboardingLanguageOption("SPANISH", "Español"),
                    ),
                    selectedLanguageId = "",
                    languageSelectionComplete = false,
                    onLanguageSelected = { selectedLanguage = it.id },
                    onStartSetup = {},
                )
            }
        }

        // 060c50a2 renamed "Start setup" to "Get started" and moved the languages into a dropdown, so
        // the menu has to be opened before "Español" exists.
        onNodeWithText("Get started").assertIsNotEnabled()
        onNodeWithText("Choose your app language").performClick()
        onNodeWithText("Español").performClick()
        runOnIdle { assertEquals("SPANISH", selectedLanguage) }
    }

    @Test
    fun setupIsEnabledAfterLanguageWasSelected() = runComposeUiTest {
        setContent {
            IosUiTestTheme {
                WelcomeScreen(
                    languageOptions = listOf(OnboardingLanguageOption("ENGLISH", "English")),
                    selectedLanguageId = "ENGLISH",
                    languageSelectionComplete = true,
                    onLanguageSelected = {},
                    onStartSetup = {},
                )
            }
        }

        onNodeWithText("Get started").assertIsEnabled()
    }
}
