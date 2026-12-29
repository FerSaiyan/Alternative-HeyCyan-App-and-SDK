package com.fersaiyan.cyanbridge.shared.ui.glasses

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.glasses.META_BETA_ACCESS_URL
import com.fersaiyan.cyanbridge.shared.glasses.MetaPairingIssue
import com.fersaiyan.cyanbridge.shared.glasses.MetaPairingIssueAction
import com.fersaiyan.cyanbridge.shared.glasses.MetaPairingIssueKind
import com.fersaiyan.cyanbridge.shared.glasses.label
import com.fersaiyan.cyanbridge.shared.ui.components.DialogActionRole
import com.fersaiyan.cyanbridge.shared.ui.components.DialogActionSpec
import com.fersaiyan.cyanbridge.shared.ui.components.DialogActions
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/**
 * A Meta pairing failure with every useful way out ([DialogActions]: one row when two fit, else a stack): the issue's main
 * action, its next steps (Open Meta AI, Try again, Install Meta AI, Request access on the website), Send logs unless
 * the issue is only a setup step, and Close. Shared by the Meta setup screen and the glasses dashboard.
 */
@Composable
fun MetaPairingIssueDialog(
    issue: MetaPairingIssue,
    onAction: (MetaPairingIssueAction) -> Unit,
    onSendLogs: () -> Unit,
    onDismiss: () -> Unit,
    icon: (@Composable () -> Unit)? = { WarningDialogIcon() },
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("meta_pairing_issue"),
        icon = icon,
        title = { Text(issue.kind?.let { stringResource(it.titleResource()) } ?: issue.title) },
        text = { Text(localizedIssueMessage(issue)) },
        confirmButton = {
            val primaryLabel = localizedPrimaryLabel(issue)
            val secondaryLabels = issue.secondaryActions.map { it to stringResource(it.labelResource()) }
            val sendLogs = stringResource(Res.string.i18n_meta_send_logs)
            val close = stringResource(Res.string.action_close)
            DialogActions(
                buildList {
                    add(DialogActionSpec(primaryLabel, DialogActionRole.PRIMARY) { onDismiss(); onAction(issue.action) })
                    secondaryLabels.forEach { (action, text) ->
                        add(DialogActionSpec(text, DialogActionRole.SECONDARY) { onDismiss(); onAction(action) })
                    }
                    if (issue.offerLogs) add(DialogActionSpec(sendLogs, DialogActionRole.SECONDARY) { onDismiss(); onSendLogs() })
                    add(DialogActionSpec(close, DialogActionRole.DISMISS, onDismiss))
                },
            )
        },
    )
}

private fun MetaPairingIssueAction.labelResource(): StringResource = when (this) {
    MetaPairingIssueAction.INSTALL_META_AI -> Res.string.i18n_meta_action_install_meta_ai
    MetaPairingIssueAction.OPEN_PAIRING -> Res.string.i18n_meta_action_try_again
    MetaPairingIssueAction.OPEN_META_AI -> Res.string.i18n_meta_action_open_meta_ai
    MetaPairingIssueAction.REQUEST_ACCESS -> Res.string.i18n_meta_action_request_access
    MetaPairingIssueAction.UPDATE_GLASSES -> Res.string.i18n_meta_action_update_in_meta_ai
}

private val REGISTER_AGAIN_KINDS = setOf(
    MetaPairingIssueKind.REGISTRATION_UNFINISHED,
    MetaPairingIssueKind.REGISTRATION_CANCELLED,
    MetaPairingIssueKind.REGISTRATION_TIMED_OUT,
    MetaPairingIssueKind.NO_INTERNET,
    MetaPairingIssueKind.REGISTRATION_FAILED,
    MetaPairingIssueKind.REGISTRATION_LOST,
)

/** The issue's main button: its action's label, or "Register again" after an unfinished registration. */
@Composable
private fun localizedPrimaryLabel(issue: MetaPairingIssue): String = when {
    issue.kind in REGISTER_AGAIN_KINDS -> stringResource(Res.string.meta_setup_register_again)
    issue.kind != null && issue.primaryLabel == issue.action.label() -> stringResource(issue.action.labelResource())
    else -> issue.primaryLabel
}

private fun MetaPairingIssueKind.titleResource(): StringResource = when (this) {
    MetaPairingIssueKind.INVITE_REQUIRED, MetaPairingIssueKind.ACCESS_NOT_ENABLED -> Res.string.i18n_meta_title_access_required
    MetaPairingIssueKind.META_AI_REQUIRED -> Res.string.i18n_meta_title_meta_ai_required
    MetaPairingIssueKind.GLASSES_UPDATE -> Res.string.i18n_meta_title_glasses_update
    MetaPairingIssueKind.GLASSES_APP_UPDATE -> Res.string.i18n_meta_title_glasses_app_update
    MetaPairingIssueKind.REGISTRATION_UNFINISHED -> Res.string.i18n_meta_title_registration_unfinished
    MetaPairingIssueKind.REGISTRATION_CANCELLED -> Res.string.i18n_meta_title_registration_cancelled
    MetaPairingIssueKind.REGISTRATION_TIMED_OUT -> Res.string.i18n_meta_title_registration_timed_out
    MetaPairingIssueKind.NO_INTERNET -> Res.string.i18n_meta_title_no_internet
    MetaPairingIssueKind.REGISTRATION_FAILED -> Res.string.i18n_meta_title_registration_failed
    MetaPairingIssueKind.REGISTRATION_LOST -> Res.string.i18n_meta_title_registration_lost
    MetaPairingIssueKind.GLASSES_NOT_WORN -> Res.string.i18n_meta_title_not_worn
    MetaPairingIssueKind.DAT_UPDATE -> Res.string.i18n_meta_title_dat_update
    MetaPairingIssueKind.WEARABLES_UNAVAILABLE -> Res.string.i18n_meta_title_wearables_unavailable
    MetaPairingIssueKind.PAIR_IN_META_AI -> Res.string.i18n_meta_title_pair_in_meta_ai
    MetaPairingIssueKind.NO_GLASSES_PAIRED -> Res.string.i18n_meta_title_no_glasses_paired
    MetaPairingIssueKind.RECONNECT_GLASSES -> Res.string.i18n_meta_title_reconnect
    MetaPairingIssueKind.ANDROID_PERMISSION, MetaPairingIssueKind.PERMISSION_NEEDED -> Res.string.i18n_meta_title_permission_needed
    MetaPairingIssueKind.GLASSES_CAMERA_DENIED -> Res.string.i18n_meta_title_camera_denied
    MetaPairingIssueKind.GLASSES_NOT_READY -> Res.string.i18n_meta_title_not_ready
    MetaPairingIssueKind.CALLBACK_FAILED -> Res.string.i18n_meta_title_callback_failed
    MetaPairingIssueKind.UNEXPECTED -> Res.string.i18n_meta_title_unexpected
}

/** The issue's built-in text in the app language; the host's setup guidance is shown as it came. */
@Composable
private fun localizedIssueMessage(issue: MetaPairingIssue): String {
    val kind = issue.kind
    if (kind == null || !issue.builtInMessage) return issue.message
    return when (kind) {
        MetaPairingIssueKind.INVITE_REQUIRED -> stringResource(Res.string.i18n_meta_msg_invite_required, META_BETA_ACCESS_URL)
        MetaPairingIssueKind.META_AI_REQUIRED -> stringResource(Res.string.i18n_meta_msg_meta_ai_required)
        MetaPairingIssueKind.GLASSES_UPDATE -> stringResource(Res.string.i18n_meta_msg_glasses_update)
        MetaPairingIssueKind.GLASSES_APP_UPDATE -> stringResource(Res.string.i18n_meta_msg_glasses_app_update)
        MetaPairingIssueKind.REGISTRATION_UNFINISHED -> stringResource(Res.string.i18n_meta_msg_registration_unfinished)
        MetaPairingIssueKind.REGISTRATION_CANCELLED -> stringResource(Res.string.i18n_meta_msg_registration_cancelled)
        MetaPairingIssueKind.REGISTRATION_TIMED_OUT -> stringResource(Res.string.i18n_meta_msg_registration_timed_out)
        MetaPairingIssueKind.NO_INTERNET -> stringResource(Res.string.i18n_meta_msg_no_internet)
        MetaPairingIssueKind.REGISTRATION_FAILED -> stringResource(Res.string.i18n_meta_msg_registration_failed)
        MetaPairingIssueKind.REGISTRATION_LOST -> stringResource(Res.string.i18n_meta_msg_registration_lost)
        MetaPairingIssueKind.GLASSES_NOT_WORN -> stringResource(Res.string.i18n_meta_msg_not_worn)
        MetaPairingIssueKind.DAT_UPDATE -> stringResource(Res.string.i18n_meta_msg_dat_update)
        MetaPairingIssueKind.ACCESS_NOT_ENABLED -> stringResource(Res.string.i18n_meta_msg_access_not_enabled, META_BETA_ACCESS_URL)
        MetaPairingIssueKind.WEARABLES_UNAVAILABLE -> stringResource(Res.string.i18n_meta_msg_wearables_unavailable, META_BETA_ACCESS_URL)
        MetaPairingIssueKind.PAIR_IN_META_AI -> stringResource(Res.string.i18n_meta_msg_pair_in_meta_ai)
        MetaPairingIssueKind.NO_GLASSES_PAIRED -> stringResource(Res.string.i18n_meta_msg_no_glasses_paired)
        MetaPairingIssueKind.RECONNECT_GLASSES -> stringResource(Res.string.i18n_meta_msg_reconnect)
        MetaPairingIssueKind.ANDROID_PERMISSION -> issue.permissionName
            ?.let { stringResource(Res.string.i18n_meta_msg_android_permission, it) }
            ?: stringResource(Res.string.i18n_meta_msg_android_permission_generic)
        MetaPairingIssueKind.GLASSES_CAMERA_DENIED -> stringResource(Res.string.i18n_meta_msg_camera_denied)
        MetaPairingIssueKind.PERMISSION_NEEDED -> stringResource(Res.string.i18n_meta_msg_permission_needed)
        MetaPairingIssueKind.GLASSES_NOT_READY -> stringResource(Res.string.i18n_meta_msg_not_ready)
        MetaPairingIssueKind.CALLBACK_FAILED -> stringResource(Res.string.i18n_meta_msg_callback_failed)
        MetaPairingIssueKind.UNEXPECTED -> stringResource(Res.string.i18n_meta_msg_unexpected)
    }
}
