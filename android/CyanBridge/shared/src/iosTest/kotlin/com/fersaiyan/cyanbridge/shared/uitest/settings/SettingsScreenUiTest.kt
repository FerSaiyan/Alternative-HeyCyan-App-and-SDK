package com.fersaiyan.cyanbridge.shared.uitest.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.runComposeUiTest
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
import com.fersaiyan.cyanbridge.shared.settings.MemoryPrivacyMode
import com.fersaiyan.cyanbridge.shared.settings.MemorySourceType
import com.fersaiyan.cyanbridge.shared.navigation.AppDestination
import com.fersaiyan.cyanbridge.shared.settings.SettingsSection
import com.fersaiyan.cyanbridge.shared.ui.settings.SettingsScreen
import com.fersaiyan.cyanbridge.shared.ui.settings.SettingsScreenActions
import com.fersaiyan.cyanbridge.shared.ui.settings.SettingsUiState
import com.fersaiyan.cyanbridge.shared.uitest.IosUiTestTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/** Port of app/src/androidTest/.../ui/settings/SettingsScreenTest.kt. */
@OptIn(ExperimentalTestApi::class)
class SettingsScreenUiTest {
    @Test
    fun opensAppearanceAndExpandsAiControls() = runComposeUiTest {
        val actions = RecordingSettingsActions()
        var expanded by mutableStateOf(emptySet<SettingsSection>())

        setContent {
            IosUiTestTheme {
                SettingsScreen(
                    state = SettingsUiState(),
                    expandedSections = expanded,
                    onToggleSection = { section ->
                        expanded = if (section in expanded) expanded - section else expanded + section
                    },
                    actions = actions,
                )
            }
        }

        onNodeWithTag("settings_appearance").performClick()
        // Android asserted "Custom AI provider" and a "Native Plugins card" hint; both are gone from the
        // shared screen: the hint became the provider picker in 362ed049 and the section was renamed
        // "AI provider" in b49ff72a. The expanded section now shows the provider description (2.6.0: local
        // model or Pro, Live on request) and the local-models button.
        onNodeWithText("AI provider").performClick()
        onNodeWithText("Choose who answers your glasses questions", substring = true)
            .assertTextContains("Start live", substring = true)
        onNodeWithText("Configure local models").assertExists()

        runOnIdle {
            assertEquals(1, actions.appearanceOpens)
            assertEquals(setOf(SettingsSection.AI_AUTOMATION), expanded)
        }

        // The simulator window is 1024x768 dp, so with AI provider expanded the later LazyColumn items
        // are not composed yet; scroll to each one first.
        val settingsList = onNode(hasScrollToNodeAction())
        settingsList.performScrollToNode(hasText("Memory Privacy"))
        onNodeWithText("Memory Privacy").performClick()
        onAllNodesWithText("Screen OCR retention (days)").assertCountEquals(0)
        settingsList.performScrollToNode(hasText("Data"))
        onNodeWithText("Data").performClick()
        settingsList.performScrollToNode(hasText("Import ChatGPT data"))
        onNodeWithText("Import ChatGPT data").assertExists()
        settingsList.performScrollToNode(hasText("Import Claude data"))
        onNodeWithText("Import Claude data").assertExists()
    }
}

private class RecordingSettingsActions : SettingsScreenActions {
    var appearanceOpens = 0

    override fun openAppearance() {
        appearanceOpens += 1
    }

    override fun onDestinationSelected(destination: AppDestination) = Unit
    override fun openAppLanguageSelection() = Unit
    override fun openSubscription() = Unit
    override fun setProviderType(type: AgentProviderType) = Unit
    override fun openLocalModels() = Unit
    override fun setDefaultImageQuestion(question: String) = Unit
    override fun resetDefaultImageQuestion() = Unit
    override fun setMemoryMode(mode: MemoryPrivacyMode) = Unit
    override fun setMemorySync(source: MemorySourceType, enabled: Boolean) = Unit
    override fun deletePassiveCapture() = Unit
    override fun lockVault() = Unit
    override fun unlockVault() = Unit
    override fun setVaultPassphrase() = Unit
    override fun clearVaultPassphrase() = Unit
    override fun resetVault() = Unit
    override fun setTranscriptStorageEnabled(enabled: Boolean) = Unit
    override fun setRedactNamesEnabled(enabled: Boolean) = Unit
    override fun setIncludeFullTranscriptionEnabled(enabled: Boolean) = Unit
    override fun exportLocalData() = Unit
    override fun importLocalData() = Unit
    override fun importChatGptData() = Unit
    override fun importClaudeData() = Unit
    override fun clearLocalData() = Unit
    override fun sendDebugLogs() = Unit
    override fun stopMeetingCapture() = Unit
}
