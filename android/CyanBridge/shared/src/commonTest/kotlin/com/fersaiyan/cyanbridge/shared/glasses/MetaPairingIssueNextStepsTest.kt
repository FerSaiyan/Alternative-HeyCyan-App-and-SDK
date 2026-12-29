package com.fersaiyan.cyanbridge.shared.glasses

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MetaPairingIssueNextStepsTest {
    private fun issue(
        installed: Boolean = true,
        error: String? = "Something unexpected",
        accessRequired: Boolean = false,
        invite: Boolean = false,
        registered: Boolean = false,
    ) = resolveMetaPairingIssue(installed, error, null, accessRequired, invite, registered)!!

    @Test
    fun missingMetaAiInInviteModeAlsoOffersTheInviteButNoLogs() {
        val i = issue(installed = false, error = "Meta AI app is not installed", invite = true)
        assertEquals(MetaPairingIssueAction.INSTALL_META_AI, i.action)
        assertEquals(listOf(MetaPairingIssueAction.REQUEST_ACCESS), i.secondaryActions)
        assertFalse(i.offerLogs)
    }

    @Test
    fun missingMetaAiOnDeveloperModeOffersOnlyTheInstall() {
        val i = issue(installed = false, error = "Meta AI app is not installed")
        assertEquals(emptyList(), i.secondaryActions)
        assertFalse(i.offerLogs)
    }

    @Test
    fun accessRequiredWithoutMetaAiAlsoOffersTheInstall() {
        val i = issue(installed = false, accessRequired = true)
        assertEquals(MetaPairingIssueAction.REQUEST_ACCESS, i.action)
        assertEquals(listOf(MetaPairingIssueAction.INSTALL_META_AI), i.secondaryActions)
        assertTrue(i.offerLogs)
    }

    @Test
    fun noGlassesPairedOffersRetryAndTheInviteWhileUnregistered() {
        val i = issue(error = "No Meta glasses are paired with this phone", invite = true)
        assertEquals(MetaPairingIssueAction.OPEN_META_AI, i.action)
        assertEquals(listOf(MetaPairingIssueAction.OPEN_PAIRING, MetaPairingIssueAction.REQUEST_ACCESS), i.secondaryActions)
        assertTrue(i.offerLogs)
    }

    @Test
    fun registeredUsersAreNotSentToTheInviteForm() {
        val i = issue(invite = true, registered = true)
        assertEquals(MetaPairingIssueAction.OPEN_PAIRING, i.action)
        assertEquals(listOf(MetaPairingIssueAction.OPEN_META_AI), i.secondaryActions)
    }

    @Test
    fun developerModeFailuresDoNotOfferTheInvite() {
        val i = issue()
        assertEquals(listOf(MetaPairingIssueAction.OPEN_META_AI), i.secondaryActions)
        assertTrue(i.offerLogs)
    }

    @Test
    fun theMainActionIsNeverRepeated() {
        val i = issue(error = "release channel not enabled", invite = true)
        assertEquals(MetaPairingIssueAction.REQUEST_ACCESS, i.action)
        assertFalse(MetaPairingIssueAction.REQUEST_ACCESS in i.secondaryActions)
    }

    /** DAT and CyanBridge error texts (support reports, DAT 1.1.0 session errors, the stall watchdog) to the dialog. */
    @Test
    fun issueForEachError() {
        data class Row(val error: String, val title: String, val label: String, val action: MetaPairingIssueAction,
            val installed: Boolean = true, val accessRequired: Boolean = false)
        val update = MetaPairingIssueAction.UPDATE_GLASSES
        val retry = MetaPairingIssueAction.OPEN_PAIRING
        listOf(
            Row("cameraPermission: All discovered devices are powered off or disconnected", "Reconnect your Meta glasses", "Open Meta AI", MetaPairingIssueAction.OPEN_META_AI),
            Row("registration: The Meta AI app is not installed on the device", "Meta AI is required", "Install Meta AI", MetaPairingIssueAction.INSTALL_META_AI, installed = false),
            Row("Meta DAT registration is unavailable for this account or app release channel", "Meta access required", "Request access", MetaPairingIssueAction.REQUEST_ACCESS, accessRequired = true),
            Row("createSession: No eligible device found", "Meta glasses are not ready", "Try again", retry),
            Row("registration: opaque sdk failure 42", "We could not finish Meta pairing", "Try again", retry),
            Row("startSession: The Meta wearable requires a firmware update", "Glasses update required", "Update in Meta AI", update),
            Row("session: The glasses app needs an update in Meta AI (DAT_APP_ON_THE_GLASSES_UPDATE_REQUIRED)", "Glasses app update required", "Update in Meta AI", update),
            Row("createSession: The installed glasses firmware requires a newer Meta DAT SDK (sdk update, INSUFFICIENT_SDK_VERSION)", "Meta DAT update required", "Try again", retry),
            Row("registration: Meta AI returned without finishing registration (still REGISTERING after 20 s)", "Meta AI didn't finish registering CyanBridge", "Register again", retry),
            Row("startSession: $META_NOT_WORN_ERROR", "Put your glasses on", "Try again", retry),
            Row("startSession: $META_REGISTRATION_LOST_ERROR", "Register CyanBridge again", "Register again", retry),
            Row("registration: ${MetaRegistrationFailure.CANCELLED.text}", "Registration cancelled", "Register again", retry),
            Row("registration: ${MetaRegistrationFailure.TIMED_OUT.text}", "Meta AI took too long", "Register again", retry),
            Row("registration: ${MetaRegistrationFailure.NO_INTERNET.text}", "No internet connection", "Register again", retry),
            Row("registration: ${MetaRegistrationFailure.UNSPECIFIED.text}", "Meta AI didn't register CyanBridge", "Register again", retry),
            Row("registration: ${MetaRegistrationFailure.REFUSED.text}", "Meta access required", "Request access", MetaPairingIssueAction.REQUEST_ACCESS),
            Row("Android permission denied: CAMERA", "Permission needed", "Try again", retry),
            Row("cameraPermission: Meta glasses camera permission was denied. Approve camera access in Meta AI and try again.", "Glasses camera not allowed", "Try again", retry),
        ).forEach { row ->
            val i = resolveMetaPairingIssue(row.installed, row.error, null, row.accessRequired)!!
            assertEquals(Triple(row.title, row.label, row.action), Triple(i.title, i.primaryLabel, i.action), row.error)
        }
        // A denied Android permission names it, never the unrelated setup guidance (emulator E2E run 2026-12-02).
        val denied = resolveMetaPairingIssue(true, "Android permission denied: CAMERA", "Meta DAT does not see the paired glasses yet.")!!
        assertTrue("CAMERA" in denied.message && "does not see" !in denied.message, denied.message)
        // With setup guidance (Android) a refusal shows it: on the Developer Mode path it is not about an invite.
        val refused = resolveMetaPairingIssue(true, "registration: ${MetaRegistrationFailure.REFUSED.text}", "Check that Developer Mode is on")!!
        assertEquals("Check that Developer Mode is on" to retry, refused.message to refused.action)
        // An update is followed by Try again once the glasses are updated.
        assertEquals(listOf(retry), issue(error = "startSession: The Meta wearable requires a firmware update", registered = true).secondaryActions)
    }

    @Test
    fun inviteModeFromChoicePathOrMetaAi() {
        assertTrue(metaInviteMode(MetaSetupChoice.EMAIL_INVITE, MetaRegistrationPath.UNKNOWN, false))
        assertTrue(metaInviteMode(MetaSetupChoice.NONE, MetaRegistrationPath.RELEASE_CHANNEL, false))
        assertTrue(metaInviteMode(MetaSetupChoice.DEVELOPER_MODE, MetaRegistrationPath.UNKNOWN, true))
        assertFalse(metaInviteMode(MetaSetupChoice.DEVELOPER_MODE, MetaRegistrationPath.DEVELOPER_MODE, false))
    }
}
