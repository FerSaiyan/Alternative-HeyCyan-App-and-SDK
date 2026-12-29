package com.fersaiyan.cyanbridge.ui

import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.runtime.mutableStateOf
import com.fersaiyan.cyanbridge.devices.metarayban.MetaRaybanManager
import com.fersaiyan.cyanbridge.devices.metarayban.MetaAccessState
import com.fersaiyan.cyanbridge.ui.theme.CyanBridgeTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class MetaPairingScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun setupPopupsGuidePermissionsRegistrationAndSeparateCameraAccess() {
        val state = mutableStateOf(MetaPairingScreenState())
        var primaryCalls = 0
        composeRule.setContent {
            CyanBridgeTheme {
                MetaPairingScreen(state.value, {}, {}, { primaryCalls++ }, {}, {})
            }
        }
        composeRule.onNodeWithText("Continue").performClick()
        composeRule.onNodeWithText("Allow Camera and Nearby devices").assertIsDisplayed()
        composeRule.onNodeWithTag("meta_setup_next_step").assertIsDisplayed()
        // The dialog and the underlying screen both have the action label.
        composeRule.onNodeWithText("Later").performClick()
        composeRule.onNodeWithTag("meta_pairing_screen").performScrollToNode(hasText("Grant required permissions"))
        composeRule.onNodeWithText("Grant required permissions").performClick()
        composeRule.runOnIdle {
            assertTrue(primaryCalls == 1)
            state.value = state.value.copy(androidCameraGranted = true, nearbyDevicesGranted = true, initialized = true,
                registrationState = MetaRaybanManager.RegistrationState.AVAILABLE)
        }
        composeRule.onNodeWithText("Authorize CyanBridge in Meta AI").assertIsDisplayed()
        composeRule.onNodeWithText("Later").performClick()
        composeRule.runOnIdle {
            state.value = state.value.copy(registrationState = MetaRaybanManager.RegistrationState.REGISTERED, availableDeviceCount = 1)
        }
        composeRule.onNodeWithText("Allow glasses camera access").assertIsDisplayed()
        composeRule.onNodeWithText("Later").performClick()
        composeRule.runOnIdle { state.value = state.value.copy(glassesCameraGranted = true) }
        composeRule.onNodeWithTag("meta_pairing_screen").performScrollToNode(hasText("Test AI image question"))
        composeRule.onNodeWithText("Test AI image question").performClick()
        composeRule.runOnIdle { assertTrue(primaryCalls == 2) }
    }

    @Test
    fun permanentlyDeniedAndroidPermissionShowsSettingsPopup() {
        composeRule.setContent {
            CyanBridgeTheme {
                MetaPairingScreen(MetaPairingScreenState(
                    androidPermissionPermanentlyDenied = true,
                    lastError = "Android permission denied: CAMERA",
                ), {}, {}, {}, {}, {})
            }
        }
        composeRule.onNodeWithText("Continue").performClick()
        composeRule.onNodeWithText("Allow permissions in Android settings").assertIsDisplayed()
    }

    @Test
    fun initialPairingNoticeIsShownAndCanSendLogs() {
        var diagnosticsClicked = false
        composeRule.setContent {
            CyanBridgeTheme {
                MetaPairingScreen(
                    state = MetaPairingScreenState(),
                    onBack = {},
                    onOpenMetaAi = {},
                    onPrimaryAction = {},
                    onRetryPairing = {},
                    onSendDiagnostics = { diagnosticsClicked = true },
                )
            }
        }

        composeRule.onNodeWithText("Meta pairing reliability notice").assertIsDisplayed()
        composeRule.onNodeWithText(
            "Some users are experiencing issues with reliable Meta Glasses pairing. If you encounter an issue and get stuck, please send the logs with an available email for the developer to better understand and fix the issue, since I am having difficulties reproducing the error on my device.",
        ).assertIsDisplayed()
        composeRule.onNodeWithText("Send logs").performClick()
        composeRule.runOnIdle { assertTrue(diagnosticsClicked) }
    }

    @Test
    fun readySetupCanStartAiImageQuestion() {
        var clicked = false
        composeRule.setContent {
            CyanBridgeTheme {
                MetaPairingScreen(
                    state = MetaPairingScreenState(
                        androidCameraGranted = true,
                        nearbyDevicesGranted = true,
                        initialized = true,
                        registrationState = MetaRaybanManager.RegistrationState.REGISTERED,
                        availableDeviceCount = 1,
                        selectedDeviceName = "Ray-Ban Meta",
                        glassesCameraGranted = true,
                    ),
                    onBack = {},
                    onOpenMetaAi = {},
                    onPrimaryAction = { clicked = true },
                    onRetryPairing = {},
                    onSendDiagnostics = {},
                )
            }
        }

        composeRule.onNodeWithText("Continue").performClick()
        composeRule.onNodeWithTag("meta_pairing_screen").assertExists()
        composeRule.onNodeWithTag("meta_pairing_screen").performScrollToNode(hasText("Ray-Ban Meta"))
        composeRule.onNodeWithText("Ray-Ban Meta").assertIsDisplayed()
        composeRule.onNodeWithTag("meta_pairing_screen").performScrollToNode(hasText("Test AI image question"))
        composeRule.onNodeWithText("Test AI image question").performClick()
        composeRule.runOnIdle { assertTrue(clicked) }
    }

    /** The glasses app's update page is always reachable for registered users, and Register waits while Meta AI settles. */
    @Test
    fun registeredUsersCanUpdateTheGlassesAppAndASettlingRegistrationWaits() {
        val state = mutableStateOf(MetaPairingScreenState(androidCameraGranted = true, nearbyDevicesGranted = true, initialized = true,
            ageConfirmed = true, registrationState = MetaRaybanManager.RegistrationState.AVAILABLE, registrationSettling = true))
        var updates = 0
        composeRule.setContent {
            CyanBridgeTheme {
                MetaPairingScreen(state.value, {}, {}, {}, {}, {}, onUpdateGlassesApp = { updates++ })
            }
        }
        composeRule.onNodeWithText("Continue").performClick()
        composeRule.onNodeWithTag("meta_pairing_screen").performScrollToNode(hasTestTag("meta_pairing_primary_action"))
        composeRule.onNodeWithTag("meta_pairing_primary_action").assert(androidx.compose.ui.test.isNotEnabled())
        composeRule.onNodeWithTag("meta_update_glasses_app").assertDoesNotExist()
        composeRule.runOnIdle {
            state.value = state.value.copy(registrationSettling = false, registrationState = MetaRaybanManager.RegistrationState.REGISTERED,
                availableDeviceCount = 1, glassesCameraGranted = true)
        }
        composeRule.onNodeWithTag("meta_pairing_screen").performScrollToNode(hasTestTag("meta_update_glasses_app"))
        composeRule.onNodeWithTag("meta_update_glasses_app").performClick()
        composeRule.runOnIdle { assertEquals(1, updates) }
    }

    /** Each kind of failure opens its dialog, and the dialog's button reaches the matching screen action. */
    @Test
    fun issueDialogsLeadToTheirActions() {
        val state = mutableStateOf(MetaPairingScreenState())
        val calls = mutableListOf<String>()
        composeRule.setContent {
            CyanBridgeTheme {
                MetaPairingScreen(
                    state.value, onBack = {}, onOpenMetaAi = { calls += "metaAi" }, onPrimaryAction = { calls += "primary" },
                    onRetryPairing = { calls += "retry" }, onSendDiagnostics = { calls += "logs" },
                    onRequestAccess = { calls += "access" }, onUpdateGlasses = { calls += "update" },
                )
            }
        }
        composeRule.onNodeWithText("Continue").performClick()
        val ready = MetaPairingScreenState(androidCameraGranted = true, nearbyDevicesGranted = true, initialized = true)
        data class Row(val state: MetaPairingScreenState, val title: String, val button: String, val call: String, val logs: Boolean = true)
        listOf(
            // A log's disconnected glasses: Meta AI, not another permission request.
            Row(MetaPairingScreenState(lastError = "cameraPermission: All discovered devices are powered off or disconnected"),
                "Reconnect your Meta glasses", "Open Meta AI", "metaAi"),
            // A setup step, not a failure: no Send logs.
            Row(MetaPairingScreenState(metaAiInstalled = false), "Meta AI is required", "Install Meta AI", "metaAi", logs = false),
            Row(ready.copy(registrationState = MetaRaybanManager.RegistrationState.REGISTERED,
                guidance = "Registration is complete, but DAT has not exposed a device yet."), "No Meta glasses paired", "Send logs", "logs"),
            Row(MetaPairingScreenState(lastError = "registration: opaque sdk failure 42"), "We could not finish Meta pairing", "Try again", "retry"),
            Row(ready.copy(metaAccessState = MetaAccessState.NEEDS_META_INVITE), "Meta access required", "Request access", "access"),
            Row(ready.copy(registrationState = MetaRaybanManager.RegistrationState.REGISTERED, availableDeviceCount = 1,
                lastError = "startSession: The Meta wearable requires a firmware update"), "Glasses update required", "Update in Meta AI", "update"),
            Row(ready.copy(registrationState = MetaRaybanManager.RegistrationState.REGISTERING, registrationStalled = true, ageConfirmed = true,
                lastError = "registration: Meta AI returned without finishing registration (still REGISTERING after 20 s)"),
                "Meta AI didn't finish registering CyanBridge", "Register again", "retry"),
        ).forEach { row ->
            composeRule.runOnIdle { calls.clear(); state.value = row.state }
            composeRule.onNode(hasText(row.title) and hasAnyAncestor(isDialog())).assertIsDisplayed()
            if (!row.logs) composeRule.onNode(hasText("Send logs") and hasAnyAncestor(isDialog())).assertDoesNotExist()
            // The screen behind the dialog can show the same label.
            composeRule.onNode(hasText(row.button) and hasAnyAncestor(isDialog())).performClick()
            composeRule.runOnIdle { assertEquals(row.title, listOf(row.call), calls) }
        }
        // Stalled REGISTERING: the main button is usable again.
        composeRule.onNodeWithTag("meta_pairing_screen").performScrollToNode(hasTestTag("meta_pairing_primary_action"))
        composeRule.onNodeWithTag("meta_pairing_primary_action").assertIsEnabled().assert(hasText("Register again"))
        // Without the 18+ confirmation the button asks for it instead of registering.
        composeRule.runOnIdle { state.value = state.value.copy(ageConfirmed = false) }
        composeRule.onNodeWithTag("meta_pairing_primary_action").assert(hasText(META_AGE_CONFIRM_LABEL))
    }
}
