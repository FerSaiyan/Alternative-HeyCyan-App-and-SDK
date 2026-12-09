package com.fersaiyan.cyanbridge.shared.uitest.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import com.fersaiyan.cyanbridge.shared.accessibility.AccessibleMode
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticReport
import com.fersaiyan.cyanbridge.shared.navigation.AppDestination
import com.fersaiyan.cyanbridge.shared.platform.SharedAppLanguage
import com.fersaiyan.cyanbridge.shared.platform.SharedBackupCounts
import com.fersaiyan.cyanbridge.shared.platform.SharedClearResult
import com.fersaiyan.cyanbridge.shared.platform.SharedRecordingsHooks
import com.fersaiyan.cyanbridge.shared.platform.SharedRecordingsProvider
import com.fersaiyan.cyanbridge.shared.platform.SharedSettingsHooks
import com.fersaiyan.cyanbridge.shared.platform.SharedSettingsPlatform
import com.fersaiyan.cyanbridge.shared.platform.SharedVaultControl
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.recordings.MeetingRecordingUiState
import com.fersaiyan.cyanbridge.shared.recordings.RecordingItem
import com.fersaiyan.cyanbridge.shared.settings.CaptureSource
import com.fersaiyan.cyanbridge.shared.settings.SettingsSection
import com.fersaiyan.cyanbridge.shared.settings.SettingsSectionPrefs
import com.fersaiyan.cyanbridge.shared.ui.SYSTEM_DEFAULT_LANGUAGE_LABEL
import com.fersaiyan.cyanbridge.shared.ui.SharedDestinationScreen
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppDialogHost
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppDialogs
import com.fersaiyan.cyanbridge.shared.uitest.IosUiTestTheme
import com.fersaiyan.cyanbridge.shared.uitest.waitUntilReal
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The shared Settings destination as the iOS host shows it, against Android 2.6.1's SettingsDestination:
 * sections open by default except Accessibility and remembered, the recording banner with Stop, and the
 * Material 3 dialogs (vault reset, passive OCR, language, debug logs).
 */
@OptIn(ExperimentalTestApi::class)
class SharedSettingsDestinationUiTest {
    private var accessibleBefore = false

    @BeforeTest
    fun setUp() {
        accessibleBefore = AccessibleMode.isOn
        AccessibleMode.setEnabled(false)
        AppPrefs.SettingsSections.store().clear()
        SharedSettingsHooks.platform = null
        SharedRecordingsHooks.provider = null
        AppDialogs.reset()
    }

    @AfterTest
    fun tearDown() {
        AccessibleMode.setEnabled(accessibleBefore)
        AppPrefs.SettingsSections.store().clear()
        SharedSettingsHooks.platform = null
        SharedRecordingsHooks.provider = null
    }

    @Test
    fun sectionsStartOpenExceptAccessibilityAndAreRemembered() = runComposeUiTest {
        var shown by mutableStateOf(true)
        setContent {
            IosUiTestTheme {
                Box {
                    if (shown) SharedDestinationScreen(destination = AppDestination.SETTINGS, onDestinationSelected = {})
                    AppDialogHost()
                }
            }
        }
        // AI provider is open at first: its local-models button is there.
        onNodeWithText("Configure local models").assertExists()
        // Accessibility is the one closed section: its switch row is not composed.
        val list = onNode(hasScrollToNodeAction())
        list.performScrollToNode(hasText("Accessibility"))
        onNodeWithTag("settings_vision_assistance").assertDoesNotExist()
        runOnIdle {
            assertEquals(SettingsSection.entries.toSet() - SettingsSection.ACCESSIBILITY, SettingsSectionPrefs.load())
        }

        // Close AI provider and open Accessibility, leave Settings and come back: both are remembered.
        list.performScrollToNode(hasText("AI provider"))
        onNodeWithText("AI provider").performClick()
        list.performScrollToNode(hasText("Accessibility"))
        onNodeWithText("Accessibility").performClick()
        shown = false
        waitForIdle()
        shown = true
        waitForIdle()
        onNodeWithText("Configure local models").assertDoesNotExist()
        onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Accessibility"))
        onNodeWithTag("settings_vision_assistance").assertExists()
        runOnIdle {
            val expanded = SettingsSectionPrefs.load()
            assertTrue(SettingsSection.AI_AUTOMATION !in expanded)
            assertTrue(SettingsSection.ACCESSIBILITY in expanded)
        }
    }

    @Test
    fun recordingBannerFollowsTheMeetingRecorderAndStops() = runComposeUiTest {
        val recorder = FakeRecordings()
        SharedRecordingsHooks.provider = recorder
        setContent {
            IosUiTestTheme {
                SharedDestinationScreen(destination = AppDestination.SETTINGS, onDestinationSelected = {})
            }
        }
        onNodeWithText("Recording active").assertDoesNotExist()
        recorder.meetingState.value = MeetingRecordingUiState(isRecording = true, captureSource = CaptureSource.BLUETOOTH_MIC)
        waitForIdle()
        onNodeWithText("Recording active").assertExists()
        onNodeWithText("Bluetooth mic").assertExists()
        onNodeWithText("Stop").performClick()
        waitForIdle()
        onNodeWithText("Recording active").assertDoesNotExist()
        runOnIdle { assertEquals(1, recorder.stops) }
    }

    @Test
    fun resetVaultAsksFirstAndPassiveOcrDeleteConfirms() = runComposeUiTest {
        val platform = FakeSettingsPlatform()
        SharedSettingsHooks.platform = platform
        setContent {
            IosUiTestTheme {
                Box {
                    SharedDestinationScreen(destination = AppDestination.SETTINGS, onDestinationSelected = {})
                    AppDialogHost()
                }
            }
        }
        val list = onNode(hasScrollToNodeAction())
        list.performScrollToNode(hasText("Reset memory vault"))
        onNodeWithText("Reset memory vault").performClick()
        waitUntilReal("Reset memory vault? shown") { onAllNodes(hasText("Reset memory vault?")).fetchSemanticsNodes().isNotEmpty() }
        dialogButton("Cancel").performClick()
        waitForIdle()
        runOnIdle { assertEquals(0, platform.fakeVault.resets) }

        list.performScrollToNode(hasText("Reset memory vault"))
        onNodeWithText("Reset memory vault").performClick()
        waitUntilReal("Reset memory vault? shown") { onAllNodes(hasText("Reset memory vault?")).fetchSemanticsNodes().isNotEmpty() }
        dialogButton("Reset").performClick()
        waitUntilReal("platform.fakeVault.resets == 1") { platform.fakeVault.resets == 1 }

        list.performScrollToNode(hasText("Delete passive OCR capture"))
        onNodeWithText("Delete passive OCR capture").performClick()
        waitUntilReal("Delete passive OCR capture? shown") { onAllNodes(hasText("Delete passive OCR capture?")).fetchSemanticsNodes().isNotEmpty() }
        dialogButton("Delete").performClick()
        waitUntilReal("platform.passiveDeletes == 1") { platform.passiveDeletes == 1 }
        // The bug this replaces: the action stopped the meeting recorder instead.
        runOnIdle { assertEquals(0, platform.meetingStops) }
    }

    @Test
    fun lockedVaultAsksForThePassphrase() = runComposeUiTest {
        val platform = FakeSettingsPlatform()
        platform.fakeVault.locked = true
        platform.fakeVault.passphrase = "correct horse"
        SharedSettingsHooks.platform = platform
        setContent {
            IosUiTestTheme {
                Box {
                    SharedDestinationScreen(destination = AppDestination.SETTINGS, onDestinationSelected = {})
                    AppDialogHost()
                }
            }
        }
        val list = onNode(hasScrollToNodeAction())
        list.performScrollToNode(hasText("Unlock vault"))
        onNodeWithText("Unlock vault").performClick()
        waitUntilReal("Unlock vault dialog shown") { onAllNodes(hasAnyAncestor(isDialog()) and hasText("Unlock vault")).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("app_dialog_text_input").performTextReplacement("correct horse")
        dialogButton("OK").performClick()
        waitUntilReal("passphrase sent") { platform.fakeVault.unlockAttempts == listOf("correct horse") }
        // Unlocked: the section now offers Lock vault.
        list.performScrollToNode(hasText("Lock vault"))
        onNodeWithText("Lock vault").assertExists()
    }

    @Test
    fun languagePickerIsTheSharedMaterialDialog() = runComposeUiTest {
        val platform = FakeSettingsPlatform()
        SharedSettingsHooks.platform = platform
        setContent {
            IosUiTestTheme {
                Box {
                    SharedDestinationScreen(destination = AppDestination.SETTINGS, onDestinationSelected = {})
                    AppDialogHost()
                }
            }
        }
        onNodeWithTag("settings_language").performClick()
        waitUntilReal("Choose app language shown") { onAllNodes(hasText("Choose app language")).fetchSemanticsNodes().isNotEmpty() }
        dialogButton("System default").assertExists()
        dialogButton("Deutsch").performClick()
        waitUntilReal("German chosen") { platform.selectedAppLanguageId == "GERMAN" }
        onNodeWithText("Choose app language").assertDoesNotExist()
    }

    @Test
    fun debugLogsFormHasIssueTypesNoteAndEmail() = runComposeUiTest {
        val platform = FakeSettingsPlatform()
        SharedSettingsHooks.platform = platform
        setContent {
            IosUiTestTheme {
                Box {
                    SharedDestinationScreen(destination = AppDestination.SETTINGS, onDestinationSelected = {})
                    AppDialogHost()
                }
            }
        }
        onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Send debug logs"))
        onNodeWithText("Send debug logs").performClick()
        waitUntilReal("Send Debug Logs shown") { onAllNodes(hasText("Send Debug Logs")).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText("P2P/WiFi sync issue").assertExists()
        onNodeWithText("Other/General").assertExists()
        onNodeWithText("What happened? (optional)").assertExists()
        // The contact email starts with the account email and is checked before sending.
        onNodeWithTag("debug_report_email").performTextReplacement("not-an-email")
        dialogButton("Send").performClick()
        onNodeWithText("Enter a valid email or leave this blank").assertExists()
        onNodeWithTag("debug_report_email").performTextReplacement("me@example.com")
        dialogButton("Voice command not working").performClick()
        dialogButton("Send").performClick()
        waitUntilReal("platform.sentReports.isNotEmpty()") { platform.sentReports.isNotEmpty() }
        runOnIdle { assertEquals(listOf("Voice command not working|me@example.com"), platform.sentReports) }
    }
}

/** A node with exactly [text] inside an open dialog (the screen behind may show the same words). */
private fun androidx.compose.ui.test.SemanticsNodeInteractionsProvider.dialogButton(text: String) =
    onNode(hasText(text) and hasAnyAncestor(isDialog()))

private class FakeRecordings : SharedRecordingsProvider {
    override val meetingState = MutableStateFlow(MeetingRecordingUiState())
    override val playingId: StateFlow<Long?> = MutableStateFlow(null)
    var stops = 0

    override suspend fun recordings(): List<RecordingItem> = emptyList()
    override fun togglePlayback(id: Long) = Unit
    override fun stopMeetingCapture() {
        stops++
        meetingState.value = MeetingRecordingUiState()
    }
    override suspend fun transcribe(id: Long, onProgress: (String) -> Unit): String = ""
    override suspend fun transcript(id: Long): String? = null
    override suspend fun delete(ids: List<Long>): Set<Long> = emptySet()
}

private class FakeVault : SharedVaultControl {
    var locked = false
    var passphrase: String? = null
    val unlockAttempts = mutableListOf<String>()
    var resets = 0
    override fun isLocked() = locked
    override fun requiresPassphrase() = passphrase != null
    override suspend fun lock() { locked = true }
    override suspend fun unlockWithDevice(): Boolean { locked = false; return true }
    override suspend fun unlockWithPassphrase(passphrase: String): Boolean {
        unlockAttempts += passphrase
        val ok = passphrase == this.passphrase
        if (ok) locked = false
        return ok
    }
    override suspend fun setPassphrase(passphrase: String) = false
    override suspend fun clearPassphrase() = Unit
    override suspend fun reset() { resets++ }
}

private class FakeSettingsPlatform : SharedSettingsPlatform {
    val fakeVault = FakeVault()
    var passiveDeletes = 0
    var meetingStops = 0
    val sentReports = mutableListOf<String>()
    override var selectedAppLanguageId: String = "SYSTEM"
    override val appLanguages = listOf(
        SharedAppLanguage("SYSTEM", SYSTEM_DEFAULT_LANGUAGE_LABEL),
        SharedAppLanguage("ENGLISH", "English"),
        SharedAppLanguage("GERMAN", "Deutsch"),
    )

    override fun selectAppLanguage(id: String) {
        selectedAppLanguageId = id
    }
    override fun appLanguageLabel() = appLanguages.first { it.id == selectedAppLanguageId }.label
    override fun openLocalModels() = Unit
    override suspend fun exportLocalData(onStarted: suspend () -> Unit): SharedBackupCounts? = null
    override suspend fun pickBackupFile(): ByteArray? = null
    override suspend fun importLocalData(backup: ByteArray) = SharedBackupCounts(0, 0, 0, 0, 0)
    override fun importChatGptData() = Unit
    override fun importClaudeData() = Unit
    override suspend fun clearLocalData() = SharedClearResult(0, emptyList())
    override fun debugReportContactEmail() = "owner@example.com"
    override suspend fun buildDebugReport(issueType: String, note: String, contactEmail: String) =
        DiagnosticReport(kotlinx.serialization.json.JsonObject(emptyMap()), "$issueType|$contactEmail", 0)
    override suspend fun sendDebugReport(report: DiagnosticReport): Result<String> {
        sentReports += report.preview
        return Result.success("log_test")
    }
    override suspend fun emailDebugReport(issueType: String, note: String, contactEmail: String, report: DiagnosticReport) = true
    override fun stopMeetingCapture() {
        meetingStops++
    }
    override val vault: SharedVaultControl = fakeVault
    override suspend fun deletePassiveCapture() {
        passiveDeletes++
    }
}
