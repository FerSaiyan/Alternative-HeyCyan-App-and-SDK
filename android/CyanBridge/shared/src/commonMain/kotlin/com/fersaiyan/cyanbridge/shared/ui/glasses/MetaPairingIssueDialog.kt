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
import com.fersaiyan.cyanbridge.shared.glasses.MetaPairingIssue
import com.fersaiyan.cyanbridge.shared.glasses.MetaPairingIssueAction
import com.fersaiyan.cyanbridge.shared.glasses.label
import com.fersaiyan.cyanbridge.shared.ui.components.DialogActionRole
import com.fersaiyan.cyanbridge.shared.ui.components.DialogActionSpec
import com.fersaiyan.cyanbridge.shared.ui.components.DialogActions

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
        title = { Text(issue.title) },
        text = { Text(issue.message) },
        confirmButton = {
            DialogActions(
                buildList {
                    add(DialogActionSpec(issue.primaryLabel, DialogActionRole.PRIMARY) { onDismiss(); onAction(issue.action) })
                    issue.secondaryActions.forEach { action ->
                        add(DialogActionSpec(action.label(), DialogActionRole.SECONDARY) { onDismiss(); onAction(action) })
                    }
                    if (issue.offerLogs) add(DialogActionSpec("Send logs", DialogActionRole.SECONDARY) { onDismiss(); onSendLogs() })
                    add(DialogActionSpec("Close", DialogActionRole.DISMISS, onDismiss))
                },
            )
        },
    )
}
