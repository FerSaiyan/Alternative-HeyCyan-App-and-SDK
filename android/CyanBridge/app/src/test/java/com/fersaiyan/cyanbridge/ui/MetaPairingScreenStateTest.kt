package com.fersaiyan.cyanbridge.ui

import com.fersaiyan.cyanbridge.devices.metarayban.MetaAccessState
import com.fersaiyan.cyanbridge.devices.metarayban.MetaRaybanManager.RegistrationState
import com.fersaiyan.cyanbridge.shared.glasses.MetaPairingIssueAction
import com.fersaiyan.cyanbridge.shared.glasses.resolveMetaPairingIssue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** The setup screen's state: its main button, the error it infers, and the dialog that error opens. */
class MetaPairingScreenStateTest {
    private val base = MetaPairingScreenState(androidCameraGranted = true, nearbyDevicesGranted = true, initialized = true,
        ageConfirmed = true)
    private val noBond = base.copy(registrationState = RegistrationState.UNAVAILABLE, metaAccessState = MetaAccessState.NEEDS_SETUP,
        noMetaGlassesBonded = true, guidance = "No Meta glasses are paired with this phone. Pair your glasses in Meta AI.")
    private val inviteNeeded = base.copy(registrationState = RegistrationState.UNAVAILABLE, metaAccessState = MetaAccessState.NEEDS_META_INVITE)
    private val stalled = base.copy(registrationState = RegistrationState.REGISTERING, registrationStalled = true,
        lastError = "registration: Meta AI returned without finishing registration (still REGISTERING after 20 s)")
    private val registered = base.copy(registrationState = RegistrationState.REGISTERED, availableDeviceCount = 1)

    @Test
    fun primaryLabels() {
        listOf(
            MetaPairingScreenState() to "Grant required permissions",
            base.copy(metaAiInstalled = false) to "Install Meta AI",
            base.copy(registrationState = RegistrationState.AVAILABLE) to "Register CyanBridge in Meta AI",
            base.copy(registrationState = RegistrationState.AVAILABLE, ageConfirmed = false) to META_AGE_CONFIRM_LABEL,
            // UNAVAILABLE before registration means no bonded Meta glasses: Meta AI, not the invite form.
            noBond to "Pair glasses in Meta AI",
            inviteNeeded to "Request Meta access",
            // Meta AI returned but DAT stayed REGISTERING: Register is offered again.
            stalled to "Register again",
            registered to "Grant glasses camera access",
            registered.copy(glassesCameraGranted = true) to "Test AI image question",
        ).forEach { (state, label) ->
            assertEquals(state.toString(), label, state.primaryLabel)
            assertEquals(label, label == "Test AI image question", state.isReadyForImageQuestion)
        }
    }

    @Test
    fun inferredErrorsAndTheirDialogs() {
        data class Row(val state: MetaPairingScreenState, val error: String?, val action: MetaPairingIssueAction?)
        listOf(
            Row(base.copy(registrationState = RegistrationState.AVAILABLE, availableDeviceCount = 1), null, null),
            Row(base.copy(metaAiInstalled = false), "Meta AI app is not installed", MetaPairingIssueAction.INSTALL_META_AI),
            // The debug mock bypasses the Meta AI requirement.
            Row(base.copy(metaAiInstalled = false, debugMockEnabled = true), null, null),
            Row(registered.copy(availableDeviceCount = 0), "No DAT device was discovered after Meta registration", MetaPairingIssueAction.OPEN_META_AI),
            Row(base.copy(registrationState = RegistrationState.UNAVAILABLE, guidance = "DAT cannot see a linked Meta wearable yet."),
                "DAT cannot see a linked Meta wearable", MetaPairingIssueAction.OPEN_PAIRING),
            Row(noBond, "No Meta glasses are paired with this phone", MetaPairingIssueAction.OPEN_META_AI),
            Row(inviteNeeded, "Meta DAT registration is unavailable for this account or app release channel", MetaPairingIssueAction.REQUEST_ACCESS),
            Row(stalled, stalled.lastError, MetaPairingIssueAction.OPEN_PAIRING),
        ).forEach { row ->
            val error = inferredMetaPairingError(row.state)
            assertEquals(row.state.toString(), row.error, error)
            // As MetaPairingScreen resolves it.
            val issue = resolveMetaPairingIssue(row.state.metaAiInstalled, error, row.state.guidance,
                row.state.metaAccessState == MetaAccessState.NEEDS_META_INVITE, row.state.inviteMode, row.state.isRegistered)
            assertEquals(row.state.toString(), row.action, issue?.action)
        }
    }

    @Test fun permanentAndroidDenialAndSeparateMetaDenialHaveActionableNextSteps() {
        val blocked = MetaPairingScreenState(androidPermissionPermanentlyDenied = true)
        assertEquals("Open Android app settings", blocked.primaryLabel)
        assertEquals("Allow permissions in Android settings", nextMetaSetupPrompt(blocked)?.title)
        val camera = base.copy(registrationState = RegistrationState.REGISTERED, availableDeviceCount = 1)
        assertEquals("Allow glasses camera access", nextMetaSetupPrompt(camera)?.title)
        assertEquals(null, nextMetaSetupPrompt(camera.copy(checkingCameraPermission = true)))
    }

    /** Meta AI's error may still turn into a registration: no "Authorize CyanBridge" popup on top of the wait. */
    @Test fun aSettlingRegistrationAsksForNothing() {
        val available = base.copy(registrationState = RegistrationState.AVAILABLE)
        assertEquals("Authorize CyanBridge in Meta AI", nextMetaSetupPrompt(available)?.title)
        assertEquals(null, nextMetaSetupPrompt(available.copy(registrationSettling = true)))
        assertEquals(null, inferredMetaPairingError(available.copy(registrationSettling = true)))
    }

    @Test fun discoveredButDisconnectedGlassesCannotBeMarkedReadyEvenWithOldAuthorization() {
        val state = registered.copy(glassesCameraGranted = true, deviceConnected = false)
        assertFalse(state.isReadyForImageQuestion)
        assertEquals("Reconnect glasses in Meta AI", state.primaryLabel)
        assertEquals("Reconnect your Meta glasses", nextMetaSetupPrompt(state)?.title)
    }
}
