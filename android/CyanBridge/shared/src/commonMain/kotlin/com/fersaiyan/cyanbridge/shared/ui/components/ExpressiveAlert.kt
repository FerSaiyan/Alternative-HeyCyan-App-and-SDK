package com.fersaiyan.cyanbridge.shared.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties

/** One dialog button; the dialog closes before [onClick] runs unless [dismissOnClick] is false. */
data class ExpressiveAlertAction(
    val label: String,
    val dismissOnClick: Boolean = true,
    val onClick: () -> Unit = {},
)

/**
 * The app's Material 3 Expressive alert: title, message (or a custom [body]) and up to three buttons in the
 * [DialogActions] layout. Android's ExpressiveDialogs draws the same dialog from Activity code; iOS hosts use it
 * instead of UIKit alerts so both platforms look and read the same.
 */
@Composable
fun ExpressiveAlert(
    title: String?,
    message: String?,
    confirm: ExpressiveAlertAction?,
    dismiss: ExpressiveAlertAction?,
    neutral: ExpressiveAlertAction? = null,
    cancelable: Boolean = true,
    close: () -> Unit,
    body: (@Composable () -> Unit)? = null,
) {
    AlertDialog(
        onDismissRequest = { if (cancelable) close() },
        properties = DialogProperties(dismissOnBackPress = cancelable, dismissOnClickOutside = cancelable),
        modifier = Modifier.testTag("expressive_alert"),
        title = title?.let { { Text(it) } },
        text = if (message == null && body == null) null else {
            {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    message?.let { Text(it) }
                    body?.invoke()
                }
            }
        },
        confirmButton = {
            DialogActions(
                listOfNotNull(
                    confirm?.toSpec(DialogActionRole.PRIMARY, close),
                    neutral?.toSpec(DialogActionRole.SECONDARY, close),
                    dismiss?.toSpec(DialogActionRole.DISMISS, close),
                ),
            )
        },
    )
}

/** Tappable entries of a list dialog (Android ExpressiveDialogs.list). */
@Composable
fun ExpressiveAlertList(items: List<String>, onSelect: (Int) -> Unit) {
    Column {
        items.forEachIndexed { index, item ->
            Text(
                text = item,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clickable(role = Role.Button) { onSelect(index) }
                    .padding(vertical = 12.dp),
            )
        }
    }
}

private fun ExpressiveAlertAction.toSpec(role: DialogActionRole, close: () -> Unit) = DialogActionSpec(label, role) {
    if (dismissOnClick) close()
    onClick()
}
