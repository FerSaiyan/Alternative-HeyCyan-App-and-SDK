package com.fersaiyan.cyanbridge.ui.accessible

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogRepository
import com.fersaiyan.cyanbridge.shared.localmodels.InstalledModelUiItem
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelCatalogUiItem
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelGenerationUiState
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelOptionField
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelsAction
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelsConfigureUiState
import com.fersaiyan.cyanbridge.shared.ui.localmodels.LocalModelsConfigureScreen
import com.fersaiyan.cyanbridge.shared.accessibility.UsagePurpose
import com.fersaiyan.cyanbridge.shared.assistant.AssistantAnswer
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.devices.ScannedDevice
import com.fersaiyan.cyanbridge.shared.glasses.GlassesDashboardAction
import com.fersaiyan.cyanbridge.shared.glasses.GlassesDashboardUiState
import com.fersaiyan.cyanbridge.shared.glasses.GlassesMediaCounts
import com.fersaiyan.cyanbridge.shared.glasses.GlassesTransferUiState
import com.fersaiyan.cyanbridge.shared.navigation.AppDestination
import com.fersaiyan.cyanbridge.shared.platform.platformCurrentTimeMillis
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
import com.fersaiyan.cyanbridge.shared.settings.MemoryPrivacyMode
import com.fersaiyan.cyanbridge.shared.settings.MemorySourceType
import com.fersaiyan.cyanbridge.shared.ui.CyanBridgeApp
import com.fersaiyan.cyanbridge.shared.ui.DeviceBindScreen
import com.fersaiyan.cyanbridge.shared.ui.accessible.AccessibleGlassesTab
import com.fersaiyan.cyanbridge.shared.ui.onboarding.UsagePurposeScreen
import com.fersaiyan.cyanbridge.shared.ui.settings.SettingsScreen
import com.fersaiyan.cyanbridge.shared.ui.settings.SettingsScreenActions
import com.fersaiyan.cyanbridge.shared.ui.settings.SettingsUiState
import com.fersaiyan.cyanbridge.ui.theme.CyanBridgeTheme
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Accessible mode for blind and low-vision users: the setup question, the simple home, the glasses
 * search and the simple settings. Besides what each control does, the tests check what a screen
 * reader relies on: radio and switch roles with their state, headings, large touch targets, and
 * that every clickable element has a label. Same cases as the iOS simulator test
 * (shared/src/iosTest/.../uitest/accessible/AccessibleModeUiTest.kt).
 */
@OptIn(ExperimentalTestApi::class)
class AccessibleModeTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Runs [block] on the rule; returns Unit so JUnit accepts the test method. */
    private fun runUi(block: ComposeContentTestRule.() -> Unit) {
        composeRule.block()
    }


    // --- Setup: "How will you use CyanBridge?" ---

    @Test
    fun purposeScreenNeedsAnExplicitChoice() = runUi {
        var confirmed: UsagePurpose? = null
        setContent {
            CyanBridgeTheme { UsagePurposeScreen(initialSelection = null, screenReaderDetected = false, onConfirm = { confirmed = it }) }
        }
        onNodeWithText("How will you use CyanBridge?").assert(isHeading())
        onNodeWithTag("usage_purpose_continue").performScrollTo().assertIsNotEnabled()
        onNodeWithTag("usage_purpose_low_vision").performScrollTo().performClick().assertIsSelected()
        onNodeWithTag("usage_purpose_continue").performScrollTo().assertIsEnabled().performClick()
        runOnIdle { assertEquals(UsagePurpose.LOW_VISION, confirmed) }
    }

    @Test
    fun purposeScreenOffersEveryOptionAsRadioButtons() = runUi {
        var confirmed: UsagePurpose? = null
        setContent {
            CyanBridgeTheme { UsagePurposeScreen(initialSelection = UsagePurpose.BLIND, screenReaderDetected = true, onConfirm = { confirmed = it }) }
        }
        listOf("blind", "low_vision", "standard", "not_said").forEach { option ->
            onNodeWithTag("usage_purpose_$option")
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, androidx.compose.ui.semantics.Role.RadioButton))
                .assertHeightIsAtLeast(48.dp)
        }
        onNodeWithTag("usage_purpose_blind").assertIsSelected()
        onNodeWithText("Prefer not to say").performScrollTo().performClick()
        onNodeWithTag("usage_purpose_continue").performScrollTo().performClick()
        runOnIdle { assertEquals(UsagePurpose.NOT_SAID, confirmed) }
    }

    // --- Home ---

    @Test
    fun homeWithoutGlassesLeadsToTheGlassesSearch() = runUi {
        val actions = mutableListOf<GlassesDashboardAction>()
        setContent {
            CyanBridgeTheme { AccessibleGlassesTab(GlassesDashboardUiState(), emptyList(), onAction = { actions += it }, onSpeak = null) }
        }
        onNodeWithTag("a11y_home_status").assert(hasTextContaining("No glasses connected."))
        onNodeWithTag("a11y_reconnect").assertDoesNotExist()
        onNodeWithTag("a11y_describe").assertDoesNotExist()
        onNodeWithTag("a11y_connect").assertHeightIsAtLeast(64.dp).performClick()
        onNodeWithTag("a11y_last_answer").performScrollTo().assert(hasTextContaining("No answers yet"))
        runOnIdle { assertEquals(listOf<GlassesDashboardAction>(GlassesDashboardAction.Scan), actions) }
    }

    @Test
    fun homeOffersReconnectForGlassesUsedBefore() = runUi {
        val actions = mutableListOf<GlassesDashboardAction>()
        setContent {
            CyanBridgeTheme {
                AccessibleGlassesTab(GlassesDashboardUiState(deviceClassLabel = "HeyCyan"), emptyList(), onAction = { actions += it }, onSpeak = null)
            }
        }
        onNodeWithTag("a11y_home_status").assert(hasTextContaining("HeyCyan glasses disconnected."))
        onNodeWithText("Reconnect HeyCyan").performClick()
        runOnIdle { assertEquals(listOf<GlassesDashboardAction>(GlassesDashboardAction.Reconnect), actions) }
    }

    @Test
    fun connectedHomeDescribesAsksAndRepeatsTheLastAnswer() = runUi {
        val actions = mutableListOf<GlassesDashboardAction>()
        val spoken = mutableListOf<String>()
        val now = platformCurrentTimeMillis()
        val answers = listOf(
            AssistantAnswer("A **red** door.", question = "What is in front of me?", aboutPhoto = true, timestamp = now - 5 * 60_000),
            AssistantAnswer("It is ten o'clock.", question = "What time is it?", timestamp = now - 3 * 3_600_000),
        )
        val connected = GlassesDashboardUiState(
            connectionLabel = "Connected", deviceClassLabel = "HeyCyan", batteryPercent = 80, showBattery = true,
            mediaCounts = GlassesMediaCounts(photos = 12, videos = 3, audio = 1),
        )
        setContent {
            CyanBridgeTheme { AccessibleGlassesTab(connected, answers, onAction = { actions += it }, onSpeak = { spoken += it }) }
        }
        onNodeWithTag("a11y_home_status").assert(
            hasTextContaining("HeyCyan glasses connected. Battery 80 percent. On the glasses: 12 photos, 3 videos and 1 audio."),
        )
        onNodeWithTag("a11y_connect").assertDoesNotExist()
        onNodeWithTag("a11y_describe").performClick()
        onNodeWithTag("a11y_ask").performClick()
        // Markdown marks are not read aloud, and the age is in words.
        onNodeWithTag("a11y_last_answer").performScrollTo()
            .assert(hasTextContaining("Photo question: What is in front of me?"))
            .assert(hasTextContaining("Answer: A red door."))
            .assert(hasTextContaining("5 minutes ago"))
        onNodeWithTag("a11y_repeat").performScrollTo().performClick()
        runOnIdle {
            assertEquals(listOf(GlassesDashboardAction.TestImageQuestion, GlassesDashboardAction.TestVoiceQuestion), actions)
            assertEquals(listOf("A red door."), spoken)
        }

        onNodeWithText("All answers: 2").performScrollTo().performClick()
        onNodeWithText("All answers").assert(isHeading())
        onNodeWithTag("a11y_answer_1").performScrollTo().assert(hasTextContaining("3 hours ago"))
        onNodeWithTag("a11y_back").performScrollTo().performClick()
        onNodeWithTag("a11y_describe").assertExists()
    }

    @Test
    fun homeHidesRepeatWhenTheHostCannotSpeak() = runUi {
        setContent {
            CyanBridgeTheme {
                AccessibleGlassesTab(
                    GlassesDashboardUiState(connectionLabel = "Connected", deviceClassLabel = "HeyCyan"),
                    listOf(AssistantAnswer("Hello.", timestamp = platformCurrentTimeMillis())),
                    onAction = {},
                    onSpeak = null,
                )
            }
        }
        onNodeWithTag("a11y_repeat").assertDoesNotExist()
        onNodeWithTag("a11y_help").performScrollTo().performClick()
        onNodeWithText("Help").assert(isHeading())
        onNodeWithText("Asking by voice").assert(isHeading())
        onNodeWithText("Processor: GPU, CPU or NPU").performScrollTo().assert(isHeading())
    }

    @Test
    fun homeMeetsScreenReaderBasics() = runUi {
        setContent {
            CyanBridgeTheme {
                AccessibleGlassesTab(
                    GlassesDashboardUiState(connectionLabel = "Connected", deviceClassLabel = "HeyCyan"),
                    listOf(AssistantAnswer("Hello.", timestamp = platformCurrentTimeMillis())),
                    onAction = {},
                    onSpeak = {},
                )
            }
        }
        assertEveryClickableIsLabelledAndLarge()
        assertTrue(onAllNodes(isHeading()).fetchSemanticsNodes().size >= 3, "title and section headings")
    }

    @Test
    fun connectedHomeWarnsAboutGlassesAudioAndDisconnects() = runUi {
        val actions = mutableListOf<GlassesDashboardAction>()
        val state = GlassesDashboardUiState(connectionLabel = "Connected", deviceClassLabel = "HeyCyan")
        setContent {
            CyanBridgeTheme { AccessibleGlassesTab(state, emptyList(), onAction = { actions += it }, onSpeak = null, audioConnected = { false }) }
        }
        onNodeWithTag("a11y_audio_missing").assert(hasTextContaining("Glasses audio not paired."))
        onNodeWithTag("a11y_disconnect").performScrollTo().assert(hasTextContaining("Disconnect glasses")).performClick()
        runOnIdle { assertEquals(listOf<GlassesDashboardAction>(GlassesDashboardAction.Disconnect), actions) }
    }

    @Test
    fun homeSaysWhyTheLastQuestionGotNoAnswer() = runUi {
        var state by mutableStateOf(
            GlassesDashboardUiState(
                connectionLabel = "Connected", deviceClassLabel = "HeyCyan",
                agentLastError = "AI request failed: authentication_required: Autenticação necessária. Faça login novamente.",
            ),
        )
        setContent { CyanBridgeTheme { AccessibleGlassesTab(state, emptyList(), onAction = {}, onSpeak = null, audioConnected = { true }) } }
        onNodeWithTag("a11y_audio_missing").assertDoesNotExist()
        onNodeWithTag("a11y_notice").assert(hasTextContaining("Sign in to your Pro account"))
        state = state.copy(agentLastError = "No question heard. Tap Test voice and speak after \"Ask.\"")
        onNodeWithTag("a11y_notice").assert(hasTextContaining("I did not hear the question."))
        state = state.copy(agentLastError = "It is sunny.")
        onNodeWithTag("a11y_notice").assertDoesNotExist()
    }

    // --- Connect my glasses ---

    private fun device(mac: String, name: String?, type: DeviceClass, rssi: Int = -50) =
        ScannedDevice(mac, name, rssi, type, selectedClass = null, userOverridden = false)

    private val scan = listOf(
        device("AA:01", "M02_3300", DeviceClass.HEY_CYAN, rssi = -45),
        device("AA:02", "AirPods Pro", DeviceClass.GENERIC_AUDIO),
        device("AA:03", "Unknown speaker", DeviceClass.UNKNOWN, rssi = -85),
    )

    private class BindCalls {
        val calls = mutableListOf<String>()
    }

    private fun ComposeContentTestRule.showSearch(recorder: BindCalls, devices: List<ScannedDevice> = scan, scanning: Boolean = false) {
        setContent {
            CyanBridgeTheme {
                DeviceBindScreen(
                    devices = devices,
                    isScanning = scanning,
                    connectingDevice = null,
                    selectedClass = DeviceClass.HEY_CYAN,
                    onScan = { recorder.calls += "scan" },
                    onPairMetaGlasses = null,
                    onSelectDevice = { recorder.calls += "select ${it.advertisedName}" },
                    onSelectedClassChange = { recorder.calls += "class $it" },
                    onConfirmConnection = { recorder.calls += "confirm" },
                    onConfirmManualProtocol = { recorder.calls += "protocol $it" },
                    onDismissConnection = { recorder.calls += "dismiss" },
                    onBack = { recorder.calls += "back" },
                    accessible = true,
                )
            }
        }
    }

    @Test
    fun searchListsOnlyGlassesAndConnectsWithOneTap() = runUi {
        val recorder = BindCalls()
        showSearch(recorder)
        onNodeWithTag("a11y_search_status").assert(hasTextContaining("1 glasses found."))
        onNodeWithText("AirPods Pro").assertDoesNotExist()
        onNodeWithText("Connect M02_3300").assert(hasTextContaining("Strong signal")).performClick()
        runOnIdle { assertEquals(listOf("select M02_3300", "protocol HEY_CYAN"), recorder.calls) }
    }

    @Test
    fun otherDevicesAreBehindASwitchAndUnknownOnesAskTheirType() = runUi {
        val recorder = BindCalls()
        showSearch(recorder)
        onNodeWithTag("a11y_show_others").performScrollTo()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Switch))
            .assert(hasTextContaining("Other devices: 2"))
            .performClick()
        onNodeWithText("Unknown speaker").performScrollTo().performClick()
        onNodeWithText("What is this device?").assert(isHeading())
        onNodeWithTag("a11y_type_hey_cyan").performClick()
        runOnIdle { assertEquals(listOf("select Unknown speaker", "protocol HEY_CYAN"), recorder.calls) }
    }

    @Test
    fun audioDevicesConnectAsAudioOnly() = runUi {
        val recorder = BindCalls()
        showSearch(recorder)
        onNodeWithTag("a11y_show_others").performScrollTo().performClick()
        onNodeWithText("AirPods Pro").performScrollTo().performClick()
        onNodeWithTag("a11y_type_generic_audio").performScrollTo().performClick()
        runOnIdle { assertEquals(listOf("select AirPods Pro", "class GENERIC_AUDIO", "confirm"), recorder.calls) }
    }

    @Test
    fun emptySearchSaysSoAndOffersSearchingAgain() = runUi {
        val recorder = BindCalls()
        showSearch(recorder, devices = emptyList())
        onNodeWithTag("a11y_search_status").assert(hasTextContaining("No glasses found."))
        onNodeWithTag("a11y_search_again").performClick()
        onNodeWithTag("a11y_back").performClick()
        runOnIdle { assertEquals(listOf("scan", "back"), recorder.calls) }
    }

    @Test
    fun searchingHidesSearchAgain() = runUi {
        showSearch(BindCalls(), devices = emptyList(), scanning = true)
        onNodeWithTag("a11y_search_status").assert(hasTextContaining("Searching"))
        onNodeWithTag("a11y_search_again").assertDoesNotExist()
        assertEveryClickableIsLabelledAndLarge()
    }

    // --- Simple settings ---

    @Test
    fun simpleSettingsPutAiAndSubscriptionFirst() = runUi {
        val actions = RecordingSettingsActions()
        setContent {
            CyanBridgeTheme {
                SettingsScreen(
                    state = SettingsUiState(
                        providerType = AgentProviderType.PRO_SUBSCRIPTION,
                        availableProviders = listOf(AgentProviderType.PRO_SUBSCRIPTION, AgentProviderType.LOCAL_AGENT),
                        visionAssistanceEnabled = true,
                    ),
                    expandedSections = emptySet(),
                    onToggleSection = {},
                    actions = actions,
                    showNavigationBar = false,
                    accessible = true,
                )
            }
        }
        onNodeWithTag("a11y_provider_pro_subscription").assertIsSelected()
        onNodeWithTag("a11y_provider_local_agent").performScrollTo().performClick()
        onNodeWithTag("a11y_settings_local_models").performScrollTo().performClick()
        onNodeWithTag("a11y_settings_pro_status").performScrollTo().assert(hasTextContaining("Plan: free"))
        onNodeWithTag("a11y_settings_subscription").performScrollTo().assert(hasTextContaining("Subscribe to Pro")).performClick()
        onNodeWithTag("a11y_settings_mode").performScrollTo()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Switch))
            .performClick()
        runOnIdle {
            assertEquals(listOf("provider LOCAL_AGENT", "local models", "subscription", "vision false"), actions.calls)
        }
        assertEveryClickableIsLabelledAndLarge()

        // "All settings" opens the full screen, which leads back to the simple page.
        onNodeWithTag("a11y_settings_all").performScrollTo().performClick()
        onNodeWithTag("settings_simple").assertExists().performClick()
        onNodeWithTag("a11y_settings_all").assertExists()
    }

    @Test
    fun standardSettingsOfferAccessibleModeFirst() = runUi {
        val actions = RecordingSettingsActions()
        setContent {
            CyanBridgeTheme {
                SettingsScreen(
                    state = SettingsUiState(),
                    expandedSections = emptySet(),
                    onToggleSection = {},
                    actions = actions,
                    showNavigationBar = false,
                    accessible = false,
                )
            }
        }
        onNodeWithTag("a11y_settings_all").assertDoesNotExist()
        onNodeWithTag("settings_simple").assertDoesNotExist()
        onNodeWithTag("settings_appearance").assertExists()
        // The card comes before every other card (the Pro card is the first one otherwise), so a screen
        // reader finds it at once.
        val card = onNodeWithTag("settings_enable_accessible_mode").fetchSemanticsNode().boundsInRoot.top
        val pro = onNodeWithTag("settings_subscription").fetchSemanticsNode().boundsInRoot.top
        assertTrue(card < pro, "accessible mode card at $card, Pro card at $pro")
        onNodeWithText("Turn on").performClick()
        runOnIdle { assertEquals(listOf("vision true"), actions.calls) }
    }

    @Test
    fun accessibleModeCardHidesOnceItIsOn() = runUi {
        setContent {
            CyanBridgeTheme {
                SettingsScreen(
                    state = SettingsUiState(visionAssistanceEnabled = true),
                    expandedSections = emptySet(),
                    onToggleSection = {},
                    actions = RecordingSettingsActions(),
                    showNavigationBar = false,
                    accessible = false,
                )
            }
        }
        onNodeWithTag("settings_enable_accessible_mode").assertDoesNotExist()
    }

    // --- Navigation shell ---

    @Test
    fun accessibleModeKeepsThreeTabs() = runUi {
        setContent {
            CyanBridgeTheme { CyanBridgeApp(useSharedDestinations = false, accessibleMode = true, onSpeakText = {}) }
        }
        onNodeWithText("Media").assertDoesNotExist()
        onNodeWithText("Plugins").assertDoesNotExist()
        onNodeWithText("Chats").assertExists()
        onNodeWithText("Settings").assertExists()
        // The Glasses tab is the app's Home in accessible mode.
        onNodeWithText("Home").assertExists()
        onNodeWithText("Glasses").assertDoesNotExist()
        onNodeWithTag("a11y_connect").assertExists()
    }

    @Test
    fun standardModeKeepsTheDashboard() = runUi {
        setContent {
            CyanBridgeTheme { CyanBridgeApp(useSharedDestinations = false, accessibleMode = false) }
        }
        onNodeWithText("Media").assertExists()
        onNodeWithTag("a11y_connect").assertDoesNotExist()
    }

    // --- Models on this phone ---

    @Test
    fun localModelsListModelsWithMemoryAndSaveTheProcessorAtOnce() = runUi {
        val actions = mutableListOf<LocalModelsAction>()
        val ids = listOf("gemma4-e2b-it-litert", "qwen3.5-0.8b-q4")
        val recommendedId = LocalModelCatalogRepository.recommendedStarterForRam(4.0)?.id
        val state = LocalModelsConfigureUiState(
            deviceSummary = "iPhone · 4 GB RAM",
            installedModels = listOf(InstalledModelUiItem("qwen.gguf", "Qwen3.5 0.8B")),
            selectedInstalledModelId = "qwen.gguf",
            catalog = ids.map { id ->
                LocalModelCatalogUiItem(id, LocalModelCatalogRepository.findById(id)!!.displayName, "", "", "Download", canDownload = true)
            },
            generation = LocalModelGenerationUiState(computeBackendOptions = listOf("GPU (Metal)", "CPU"), computeBackendIndex = 0),
        )
        setContent { CyanBridgeTheme { LocalModelsConfigureScreen(state = state, onAction = { actions += it }, accessible = true) } }

        onNodeWithTag("a11y_models_ram").assert(hasTextContaining("Phone memory: 4 GB"))
        onNodeWithTag("a11y_installed_qwen.gguf").performScrollTo().assertIsSelected()
        onNodeWithTag("a11y_processor_gpu").performScrollTo().assertIsSelected().assert(hasTextContaining("GPU, fastest"))
        onNodeWithTag("a11y_processor_cpu").performScrollTo().performClick()
        val catalogNode = onNodeWithTag("a11y_catalog_${ids[0]}").performScrollTo()
        catalogNode.assert(hasTextContaining("GB of memory"))
        if (recommendedId == ids[0]) catalogNode.assert(hasTextContaining("Recommended"))
        catalogNode.performClick()
        runOnIdle {
            assertEquals(
                listOf(
                    LocalModelsAction.SelectOption(LocalModelOptionField.COMPUTE_BACKEND, 1),
                    LocalModelsAction.SaveGenerationSettings,
                    LocalModelsAction.DownloadCatalogModel(ids[0]),
                ),
                actions,
            )
        }
        assertEveryClickableIsLabelledAndLarge()
    }

    @Test
    fun deletingAModelAsksFirstAndAllOptionsOpensTheFullScreen() = runUi {
        val actions = mutableListOf<LocalModelsAction>()
        val state = LocalModelsConfigureUiState(
            installedModels = listOf(InstalledModelUiItem("m.gguf", "Model M")),
            selectedInstalledModelId = "m.gguf",
        )
        setContent { CyanBridgeTheme { LocalModelsConfigureScreen(state = state, onAction = { actions += it }, accessible = true) } }
        onNodeWithTag("a11y_models_remove").performScrollTo().performClick()
        runOnIdle { assertEquals(emptyList(), actions) }
        onNodeWithTag("a11y_models_remove").assert(hasTextContaining("Tap again to delete")).performClick()
        onNodeWithTag("a11y_models_test").performScrollTo().performClick()
        runOnIdle { assertEquals(listOf(LocalModelsAction.RemoveSelectedModel, LocalModelsAction.RunWarmup), actions) }
        onNodeWithTag("a11y_models_all_options").performScrollTo().performClick()
        onNodeWithText("Local models").assertExists()
    }

    @Test
    fun importMediaStartsAndStopsTheTransfer() = runUi {
        val actions = mutableListOf<GlassesDashboardAction>()
        var state by mutableStateOf(GlassesDashboardUiState(connectionLabel = "Connected", deviceClassLabel = "HeyCyan", showMediaSync = true))
        setContent { CyanBridgeTheme { AccessibleGlassesTab(state, emptyList(), onAction = { actions += it }, onSpeak = null) } }
        onNodeWithTag("a11y_import_media").performScrollTo().assert(hasTextContaining("Import media")).performClick()
        state = state.copy(transfer = GlassesTransferUiState(isVisible = true, progress = 0.43f))
        onNodeWithTag("a11y_import_media").assertDoesNotExist()
        onNodeWithTag("a11y_import_status").performScrollTo().assert(hasTextContaining("Importing media: 40 percent."))
        onNodeWithTag("a11y_stop_import").performScrollTo().performClick()
        runOnIdle { assertEquals(listOf(GlassesDashboardAction.StartSync, GlassesDashboardAction.StopSync), actions) }
    }

    @Test
    fun localModelsListOnlyThreeModelsWithAKnownMemoryNeed() = runUi {
        val known = LocalModelCatalogRepository.curatedModels.filter { it.minRamGb > 0.0 }.map { it.id }
        val catalog = (listOf("not-in-catalog") + known.take(5)).map { id ->
            LocalModelCatalogUiItem(id, id, "", "", "Download", canDownload = true)
        }
        setContent {
            CyanBridgeTheme {
                LocalModelsConfigureScreen(state = LocalModelsConfigureUiState(catalog = catalog), onAction = {}, accessible = true)
            }
        }
        known.take(3).forEach { onNodeWithTag("a11y_catalog_$it").assertExists() }
        known.drop(3).take(2).forEach { onNodeWithTag("a11y_catalog_$it").assertDoesNotExist() }
        onNodeWithTag("a11y_catalog_not-in-catalog").assertDoesNotExist()
        onNodeWithTag("a11y_models_help").performScrollTo().performClick()
        onNodeWithText("Models and memory").performScrollTo().assert(isHeading())
    }

    @Test
    fun simpleSettingsOpenHelp() = runUi {
        setContent {
            CyanBridgeTheme {
                SettingsScreen(
                    state = SettingsUiState(),
                    expandedSections = emptySet(),
                    onToggleSection = {},
                    actions = RecordingSettingsActions(),
                    showNavigationBar = false,
                    accessible = true,
                )
            }
        }
        onNodeWithTag("a11y_settings_help").performScrollTo().performClick()
        onNodeWithText("Help").assert(isHeading())
        onNodeWithTag("a11y_back").performClick()
        onNodeWithTag("a11y_settings_help").assertExists()
    }

    // --- Helpers ---

    private fun hasTextContaining(text: String) = SemanticsMatcher("text contains \"$text\"") { node ->
        val texts = node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
            node.config.getOrNull(SemanticsProperties.EditableText)?.text.let { listOfNotNull(it) }
        texts.any { it.contains(text) }
    }

    /** Every clickable node has a text or a content description, and is at least 48 dp tall. */
    private fun ComposeContentTestRule.assertEveryClickableIsLabelledAndLarge() {
        val clickables = onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick), useUnmergedTree = false)
            .fetchSemanticsNodes()
        assertTrue(clickables.isNotEmpty())
        clickables.forEach { node ->
            val label = node.config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString { it.text } +
                node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().joinToString()
            assertTrue(label.isNotBlank(), "clickable without a label: ${node.config}")
            val heightDp = node.size.height / density.density
            assertTrue(heightDp >= 47.5f, "\"$label\" is only $heightDp dp tall")
        }
    }
}

private class RecordingSettingsActions : SettingsScreenActions {
    val calls = mutableListOf<String>()

    override fun setProviderType(type: AgentProviderType) { calls += "provider $type" }
    override fun openLocalModels() { calls += "local models" }
    override fun openSubscription() { calls += "subscription" }
    override fun setVisionAssistanceEnabled(enabled: Boolean) { calls += "vision $enabled" }
    override fun openAppearance() { calls += "appearance" }
    override fun onDestinationSelected(destination: AppDestination) = Unit
    override fun openAppLanguageSelection() = Unit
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
