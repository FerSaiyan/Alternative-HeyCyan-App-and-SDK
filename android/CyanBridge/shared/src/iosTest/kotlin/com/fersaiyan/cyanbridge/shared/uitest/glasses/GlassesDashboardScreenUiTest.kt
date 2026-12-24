package com.fersaiyan.cyanbridge.shared.uitest.glasses

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import com.fersaiyan.cyanbridge.shared.glasses.AiWakeWordRoute
import com.fersaiyan.cyanbridge.shared.glasses.FirmwarePatchRequestUiState
import com.fersaiyan.cyanbridge.shared.glasses.GlassesDashboardAction
import com.fersaiyan.cyanbridge.shared.glasses.GlassesDashboardUiState
import com.fersaiyan.cyanbridge.shared.glasses.MetaRaybanUiState
import com.fersaiyan.cyanbridge.shared.glasses.OtaChips
import com.fersaiyan.cyanbridge.shared.glasses.OtaFirmwareSource
import com.fersaiyan.cyanbridge.shared.glasses.OtaTargetSelection
import com.fersaiyan.cyanbridge.shared.glasses.WifiAdbDebugUiState
import com.fersaiyan.cyanbridge.shared.plugins.NativePluginIds
import com.fersaiyan.cyanbridge.shared.plugins.NativePluginShortcutAction
import com.fersaiyan.cyanbridge.shared.plugins.NativePluginShortcutButton
import com.fersaiyan.cyanbridge.shared.plugins.NativePluginShortcutUiState
import com.fersaiyan.cyanbridge.shared.ui.glasses.GlassesDashboardScreen
import com.fersaiyan.cyanbridge.shared.uitest.IosUiTestTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/** Port of app/src/androidTest/.../ui/glasses/GlassesDashboardScreenTest.kt. */
@OptIn(ExperimentalTestApi::class)
class GlassesDashboardScreenUiTest {
    @Test
    fun rendersCapabilityGatedControlsAndDispatchesActions() = runComposeUiTest {
        var action: GlassesDashboardAction? = null
        setContent {
            IosUiTestTheme {
                GlassesDashboardScreen(
                    state = GlassesDashboardUiState(
                        connectionLabel = "Connected - Cyan",
                        deviceClassLabel = "HeyCyan",
                        showHeyCyanControls = true,
                    ),
                    onAction = { action = it },
                )
            }
        }

        onNodeWithTag("glasses_dashboard").assertIsDisplayed()
        onNodeWithText("Connected - Cyan").assertIsDisplayed()
        onNodeWithText("Test voice").performClick()

        runOnIdle {
            assertEquals(GlassesDashboardAction.TestVoiceQuestion, action)
        }

        onNodeWithText("Test image AI description").performClick()
        runOnIdle {
            assertEquals(GlassesDashboardAction.TestImageQuestion, action)
        }
    }

    @Test
    fun heyCyanImageRouteRequiresConfirmation() = runComposeUiTest {
        var action: GlassesDashboardAction? = null
        setContent {
            IosUiTestTheme {
                GlassesDashboardScreen(
                    state = GlassesDashboardUiState(
                        showHeyCyanControls = true,
                        showAiWakeWordRouting = true,
                        aiWakeWordRoute = AiWakeWordRoute.VOICE_QUESTION,
                    ),
                    onAction = { action = it },
                )
            }
        }

        onNodeWithTag("ai_wake_word_route_image_question").performClick()
        onNodeWithTag("ai_wake_word_image_warning").assertIsDisplayed()
        runOnIdle { assertEquals(null, action) }

        onNodeWithTag("ai_wake_word_image_warning_confirm").performClick()
        runOnIdle {
            assertEquals(
                GlassesDashboardAction.SetAiWakeWordRoute(AiWakeWordRoute.IMAGE_QUESTION),
                action,
            )
        }
    }

    @Test
    fun eyevueImageRouteDoesNotShowHeyCyanWarning() = runComposeUiTest {
        var action: GlassesDashboardAction? = null
        setContent {
            IosUiTestTheme {
                GlassesDashboardScreen(
                    state = GlassesDashboardUiState(
                        showEyevueControls = true,
                        showAiWakeWordRouting = true,
                        aiWakeWordRoute = AiWakeWordRoute.VOICE_QUESTION,
                    ),
                    onAction = { action = it },
                )
            }
        }

        onNodeWithTag("ai_wake_word_route_image_question").performClick()
        onAllNodesWithText("Use image questions for HeyCyan?").assertCountEquals(0)
        runOnIdle {
            assertEquals(
                GlassesDashboardAction.SetAiWakeWordRoute(AiWakeWordRoute.IMAGE_QUESTION),
                action,
            )
        }
    }

    @Test
    fun keepsCoreGlassesActionsVisibleAndMediaButtonsInAdvancedControls() = runComposeUiTest {
        setContent {
            IosUiTestTheme {
                GlassesDashboardScreen(
                    state = GlassesDashboardUiState(
                        showHeyCyanControls = true,
                        showAdvancedControls = true,
                        showMediaSync = true,
                        controlsGuideAvailable = true,
                    ),
                    onAction = {},
                )
            }
        }

        onNodeWithText("Sync data over Wi-Fi").assertExists()
        onNodeWithText("Test voice").assertExists()
        onNodeWithText("Test image AI description").assertExists()
        onNodeWithText("Tutorial: glasses features").assertExists()
        onAllNodesWithText("Meeting capture").assertCountEquals(0)
        // Photo, video, audio and count sit in the collapsed Advanced card.
        onAllNodesWithText("Photo").assertCountEquals(0)
        onAllNodesWithText("Video").assertCountEquals(0)
        onAllNodesWithText("Audio").assertCountEquals(0)
        onAllNodesWithText("Count").assertCountEquals(0)
        // The advanced card is the last LazyColumn item, below the 768 dp simulator window.
        onNodeWithTag("glasses_dashboard").performScrollToNode(hasText("Show advanced controls"))
        onNodeWithText("Show advanced controls").assertExists()
    }

    @Test
    fun showsMediaButtonsInsideExpandedAdvancedControls() = runComposeUiTest {
        var action: GlassesDashboardAction? = null
        setContent {
            IosUiTestTheme {
                GlassesDashboardScreen(
                    state = GlassesDashboardUiState(
                        showHeyCyanControls = true,
                        showAdvancedControls = true,
                        advancedExpanded = true,
                    ),
                    onAction = { action = it },
                )
            }
        }

        onNodeWithTag("glasses_dashboard").performScrollToNode(hasText("Count"))
        onNodeWithText("Photo").assertExists()
        onNodeWithText("Video").assertExists()
        onNodeWithText("Audio").assertExists()
        onNodeWithText("Count").performClick()
        runOnIdle { assertEquals(GlassesDashboardAction.RequestMediaCount, action) }
    }

    @Test
    fun keepsMediaButtonsInTheCoreControlsWithoutAnAdvancedCard() = runComposeUiTest {
        setContent {
            IosUiTestTheme {
                GlassesDashboardScreen(
                    state = GlassesDashboardUiState(
                        showTuneBudsControls = true,
                        showAdvancedControls = false,
                    ),
                    onAction = {},
                )
            }
        }

        onNodeWithTag("glasses_dashboard").performScrollToNode(hasText("Count"))
        onNodeWithText("Photo").assertExists()
        onNodeWithText("Count").assertExists()
        onAllNodesWithText("Show advanced controls").assertCountEquals(0)
    }

    @Test
    fun leavesNoSpaceForAnUnselectedNativePluginShortcut() = runComposeUiTest {
        setContent {
            IosUiTestTheme {
                GlassesDashboardScreen(
                    state = GlassesDashboardUiState(),
                    onAction = {},
                )
            }
        }

        onAllNodesWithTag("native_plugin_shortcut_empty").assertCountEquals(0)
        onAllNodesWithTag("native_plugin_shortcut_meeting_spark_notes").assertCountEquals(0)
    }

    @Test
    fun captureSettingsKeepOnlyWearingDetection() = runComposeUiTest {
        setContent {
            IosUiTestTheme {
                GlassesDashboardScreen(
                    state = GlassesDashboardUiState(
                        showHeyCyanControls = true,
                        showCaptureSettings = true,
                        wearingDetectionEnabled = true,
                    ),
                    onAction = {},
                )
            }
        }

        onNodeWithTag("wearing_detection_switch").assertIsDisplayed()
        onAllNodesWithTag("glasses_recording_settings").assertCountEquals(0)
        onAllNodesWithText("Glasses capture settings").assertCountEquals(0)
        onAllNodesWithText("Maximum video length").assertCountEquals(0)
        onAllNodesWithText("Maximum audio length").assertCountEquals(0)
        onAllNodesWithText("Load settings from glasses").assertCountEquals(0)
    }

    @Test
    fun tuneBudsAdvancedShowsOnlyValidatedSharedSections() = runComposeUiTest {
        setContent {
            IosUiTestTheme {
                GlassesDashboardScreen(
                    state = GlassesDashboardUiState(
                        showTuneBudsControls = true,
                        showAdvancedControls = true,
                        showAdvancedLocalAgent = true,
                        showAdvancedDeviceInfo = true,
                        advancedExpanded = true,
                        deviceInfoLabel = "Model: E1749  Firmware: 0.1.0.6  Coprocessor: 1.0.1.1.4",
                    ),
                    onAction = {},
                )
            }
        }

        // The wake-word routes would sit in the core controls, the top item; check them while that item
        // is composed. The advanced card is the last LazyColumn item, below the 768 dp simulator window.
        onNodeWithTag("glasses_core_controls").assertExists()
        onAllNodesWithTag("ai_wake_word_route_controls").assertCountEquals(0)
        onNodeWithTag("glasses_dashboard").performScrollToNode(hasTestTag("advanced_controls_toggle"))
        onNodeWithTag("advanced_controls_toggle").assertIsDisplayed()
        onAllNodesWithTag("advanced_local_agent").assertCountEquals(0)
        onAllNodesWithTag("advanced_device_info").assertCountEquals(1)
        onAllNodesWithText("Model: E1749  Firmware: 0.1.0.6  Coprocessor: 1.0.1.1.4")
            .assertCountEquals(1)
        onAllNodesWithTag("glasses_recording_settings").assertCountEquals(0)
        onAllNodesWithTag("ai_wake_word_route_controls").assertCountEquals(0)
        onAllNodesWithTag("advanced_image_quality").assertCountEquals(0)
        onAllNodesWithTag("advanced_developer_tools").assertCountEquals(0)
        onAllNodesWithTag("advanced_ota").assertCountEquals(0)
        onAllNodesWithText("Volume").assertCountEquals(0)
    }

    @Test
    fun metaKeepsAssistantActionsButHidesHeyCyanMediaControls() = runComposeUiTest {
        setContent {
            IosUiTestTheme {
                GlassesDashboardScreen(
                    state = GlassesDashboardUiState(
                        connectionLabel = "Meta Ray-Ban ready",
                        deviceClassLabel = "Meta Rayban",
                        showMetaRaybanControls = true,
                        metaRayban = MetaRaybanUiState(canCapturePhoto = true),
                    ),
                    onAction = {},
                )
            }
        }

        onNodeWithTag("glasses_assistant_controls").assertExists()
        onNodeWithText("Test voice").assertExists()
        // Pairing is via Scan → Pair Meta Glasses; dashboard is read-only status only
        onAllNodesWithText("Register").assertCountEquals(0)
        onAllNodesWithText("Open pairing").assertCountEquals(0)
        onAllNodesWithText("Unregister").assertCountEquals(0)
        onAllNodesWithText("Open Meta AI").assertCountEquals(0)
        onNodeWithTag("meta_rayban_registration_status").assertExists()
        onAllNodesWithText("Video").assertCountEquals(0)
        onAllNodesWithText("Sync data over Wi-Fi").assertCountEquals(0)
        // Video stream reserved for Gemini Live; photo via Test image AI (assistant controls)
        onAllNodesWithText("Start session").assertCountEquals(0)
        onAllNodesWithText("Start stream").assertCountEquals(0)
        onAllNodesWithText("Capture photo").assertCountEquals(0)
        onNodeWithTag("meta_rayban_controls").assertIsDisplayed()
        onNodeWithText("Scan → Pair Meta Glasses for setup. Use Test image AI / Test voice for photos. Video stream is reserved for future Gemini Live.").assertExists()
    }

    @Test
    fun metaErrorKeepsDiagnosticsActionVisible() = runComposeUiTest {
        var action: GlassesDashboardAction? = null
        setContent {
            IosUiTestTheme {
                GlassesDashboardScreen(
                    state = GlassesDashboardUiState(
                        showMetaRaybanControls = true,
                        metaRayban = MetaRaybanUiState(lastError = "startSession: registration required"),
                    ),
                    onAction = { action = it },
                )
            }
        }

        onNodeWithText("Meta glasses are not ready").assertIsDisplayed()
        onNode(hasText("Send logs") and hasAnyAncestor(isDialog())).performClick()
        runOnIdle { assertEquals(GlassesDashboardAction.MetaSendDiagnostics, action) }
    }

    @Test
    fun metaErrorInInviteModeAlsoOffersTheInviteAndMetaAi() = runComposeUiTest {
        setContent {
            IosUiTestTheme {
                GlassesDashboardScreen(
                    state = GlassesDashboardUiState(
                        showMetaRaybanControls = true,
                        metaRayban = MetaRaybanUiState(lastError = "startSession: registration required", inviteMode = true),
                    ),
                    onAction = {},
                )
            }
        }

        onNodeWithText("Meta glasses are not ready").assertIsDisplayed()
        for (label in listOf("Try again", "Open Meta AI", "Request access", "Send logs", "Close")) {
            onNode(hasText(label) and hasAnyAncestor(isDialog())).assertIsDisplayed()
        }
    }

    @Test
    fun missingMetaAiShowsInstallDialog() = runComposeUiTest {
        var action: GlassesDashboardAction? = null
        setContent {
            IosUiTestTheme {
                GlassesDashboardScreen(
                    state = GlassesDashboardUiState(
                        showMetaRaybanControls = true,
                        metaRayban = MetaRaybanUiState(
                            metaAiInstalled = false,
                            lastError = "registration: The Meta AI app is not installed on the device",
                        ),
                    ),
                    onAction = { action = it },
                )
            }
        }

        onNodeWithText("Meta AI is required").assertIsDisplayed()
        onNodeWithText("Install Meta AI").performClick()
        runOnIdle { assertEquals(GlassesDashboardAction.MetaOpenMetaAi, action) }
    }

    @Test
    fun metaUnavailableShowsActionableSetupGuidance() = runComposeUiTest {
        setContent {
            IosUiTestTheme {
                GlassesDashboardScreen(
                    state = GlassesDashboardUiState(
                        showMetaRaybanControls = true,
                        metaRayban = MetaRaybanUiState(
                            registrationLabel = "UNAVAILABLE",
                            setupGuidance = "Pair supported glasses in Meta AI first.",
                            canRegister = true,
                        ),
                    ),
                    onAction = {},
                )
            }
        }

        onNodeWithTag("meta_rayban_setup_guidance").assertIsDisplayed()
        onNodeWithText("Pair supported glasses in Meta AI first.").assertIsDisplayed()
    }

    @Test
    fun rendersSelectedNativePluginShortcutsAndDispatchesAction() = runComposeUiTest {
        var action: GlassesDashboardAction? = null
        setContent {
            IosUiTestTheme {
                GlassesDashboardScreen(
                    state = GlassesDashboardUiState(
                        nativePluginShortcut = NativePluginShortcutUiState(
                            id = NativePluginIds.MEETING_SPARK_NOTES,
                            title = "Meeting Spark Notes",
                            description = "Capture meeting speech.",
                            isEnabled = false,
                            buttons = listOf(
                                NativePluginShortcutButton(NativePluginShortcutAction.START, "Start capture"),
                                NativePluginShortcutButton(NativePluginShortcutAction.STOP, "Stop capture"),
                                NativePluginShortcutButton(NativePluginShortcutAction.SUMMARIZE, "Summarize"),
                            ),
                        ),
                    ),
                    onAction = { action = it },
                )
            }
        }

        onNodeWithText("Meeting Spark Notes shortcuts").assertIsDisplayed()
        onNodeWithText("Start capture").performClick()
        runOnIdle {
            assertEquals(
                GlassesDashboardAction.RunNativePluginShortcut(NativePluginShortcutAction.START),
                action,
            )
        }
    }

    @Test
    fun privilegedWifiAdbRequiresExplicitRiskAcknowledgement() = runComposeUiTest {
        var action: GlassesDashboardAction? = null
        setContent {
            IosUiTestTheme {
                GlassesDashboardScreen(
                    state = GlassesDashboardUiState(
                        wifiAdbDebug = WifiAdbDebugUiState(isAvailable = true),
                    ),
                    onAction = { action = it },
                )
            }
        }

        onNodeWithText("Start ADB relay").performClick()
        onNodeWithText("Privileged ADB risk").assertIsDisplayed()
        onNodeWithTag("wifi_adb_confirm_start").assertIsNotEnabled()
        runOnIdle { assertEquals(null, action) }

        onNodeWithTag("wifi_adb_risk_acknowledgement").performClick()
        onNodeWithTag("wifi_adb_confirm_start").assertIsEnabled().performClick()

        onAllNodesWithText("Privileged ADB risk").assertCountEquals(0)
        runOnIdle {
            assertEquals(GlassesDashboardAction.RequestStartWifiAdbDebug, action)
        }
    }

    @Test
    fun otaSourcePickerRequiresCompatibilityAcknowledgement() = runComposeUiTest {
        var action: GlassesDashboardAction? = null
        setContent {
            IosUiTestTheme {
                GlassesDashboardScreen(
                    state = GlassesDashboardUiState(
                        showHeyCyanControls = true,
                        showAdvancedControls = true,
                        showAdvancedOta = true,
                        advancedExpanded = true,
                    ),
                    onAction = { action = it },
                )
            }
        }

        onNodeWithTag("glasses_dashboard").performScrollToNode(hasText("Choose combined OTA files"))
        onNodeWithText("Choose combined OTA files").performClick()
        onNodeWithTag("ota_firmware_source_picker").assertIsDisplayed()
        onNodeWithTag("ota_firmware_chips_camera").assertIsNotEnabled()

        onNodeWithTag("ota_firmware_risk_acknowledgement").performClick()
        onNodeWithTag("ota_firmware_chips_camera").assertIsEnabled().performClick()

        runOnIdle {
            assertEquals(
                GlassesDashboardAction.RequestOtaFirmware(OtaFirmwareSource.PERSONAL_FILE, OtaChips.CAMERA),
                action,
            )
        }
    }

    @Test
    fun unavailableFirmwareCanSendAnExactVersionPatchRequest() = runComposeUiTest {
        var action: GlassesDashboardAction? = null
        setContent {
            IosUiTestTheme {
                GlassesDashboardScreen(
                    state = GlassesDashboardUiState(
                        showAdvancedOta = true,
                        firmwarePatchRequest = FirmwarePatchRequestUiState(
                            source = OtaFirmwareSource.STEALTH_CATALOG,
                            target = OtaTargetSelection.V821_WIFI,
                            targetHardwareVersion = "WIFIAM01G1_V9.2",
                            targetFirmwareVersion = "WIFIAM01G1_1.00.23_2510111600",
                            wifiHardwareVersion = "WIFIAM01G1_V9.2",
                            wifiFirmwareVersion = "WIFIAM01G1_1.00.23_2510111600",
                            bleHardwareVersion = "AM01G1_V9.2",
                            bleFirmwareVersion = "AM01G1_9.20.03_260112",
                            relayMessage = "No approved exact-base patch is available.",
                        ),
                    ),
                    onAction = { action = it },
                )
            }
        }

        onNodeWithTag("firmware_patch_request_dialog").assertIsDisplayed()
        onNodeWithTag("firmware_patch_request_send").assertIsNotEnabled()
        onNodeWithTag("firmware_patch_request_email")
            .performTextInput("owner@example.com")
        onNodeWithTag("firmware_patch_request_send").assertIsEnabled().performClick()

        runOnIdle {
            assertEquals(
                GlassesDashboardAction.SubmitFirmwarePatchRequest("owner@example.com"),
                action,
            )
        }
    }

    @Test
    fun unavailableFirmwarePatchRequestCanBeCancelled() = runComposeUiTest {
        var action: GlassesDashboardAction? = null
        setContent {
            IosUiTestTheme {
                GlassesDashboardScreen(
                    state = GlassesDashboardUiState(
                        showAdvancedOta = true,
                        firmwarePatchRequest = FirmwarePatchRequestUiState(
                            source = OtaFirmwareSource.DEBUG_CATALOG,
                            target = OtaTargetSelection.JIELI_BLE,
                            targetHardwareVersion = "AM01G1_V9.2",
                            targetFirmwareVersion = "AM01G1_9.20.03_260112",
                            wifiHardwareVersion = "WIFIAM01G1_V9.2",
                            wifiFirmwareVersion = "WIFIAM01G1_1.00.23_2510111600",
                            bleHardwareVersion = "AM01G1_V9.2",
                            bleFirmwareVersion = "AM01G1_9.20.03_260112",
                            relayMessage = "No approved exact-base patch is available.",
                        ),
                    ),
                    onAction = { action = it },
                )
            }
        }

        onNodeWithTag("firmware_patch_request_cancel").performClick()
        runOnIdle {
            assertEquals(GlassesDashboardAction.DismissFirmwarePatchRequest, action)
        }
    }
}
