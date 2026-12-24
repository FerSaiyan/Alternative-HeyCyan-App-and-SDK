package com.fersaiyan.cyanbridge.shared.ui.pro

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.ui.components.DialogActionRole
import com.fersaiyan.cyanbridge.shared.ui.components.DialogActionSpec
import com.fersaiyan.cyanbridge.shared.ui.components.DialogActions
import org.jetbrains.compose.resources.stringResource

/**
 * Asked for every custom firmware request, before anything is sent (owner 2026-12-23): the patches are experimental,
 * and downloading and installing the firmware means accepting the risks. Back or a tap outside sends nothing.
 */
@Composable
fun CustomFirmwareRiskDialog(onAccept: (shownText: String) -> Unit, onDismiss: () -> Unit) {
    val title = stringResource(Res.string.customization_risk_title)
    val body = stringResource(Res.string.customization_risk_body)
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("customization_risk_dialog"),
        icon = { Icon(Icons.Outlined.WarningAmber, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
        title = { Text(title, textAlign = TextAlign.Center) },
        text = {
            Text(
                body,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.verticalScroll(rememberScrollState()).testTag("customization_risk_text"),
            )
        },
        confirmButton = {
            DialogActions(
                listOf(
                    DialogActionSpec(stringResource(Res.string.customization_risk_accept), DialogActionRole.PRIMARY) { onAccept("$title\n$body") },
                    DialogActionSpec(stringResource(Res.string.customization_cancel_build), DialogActionRole.DISMISS, onDismiss),
                ),
            )
        },
        shape = MaterialTheme.shapes.extraLarge,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    )
}
