package com.fersaiyan.cyanbridge.shared.ui.localmodels

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.localmodels.ModelExpectation
import com.fersaiyan.cyanbridge.shared.localmodels.ModelExpectationText
import org.jetbrains.compose.resources.stringResource

/**
 * "What to expect on this phone" before a local model downloads (onboarding's model step): size and download time,
 * the one-time optimization, and answer times ([ModelExpectationText]). Settings shows the same text as a ScreenDialog.
 */
@Composable
fun ModelExpectationDialog(
    expectation: ModelExpectation,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val texts by produceState<ModelExpectationText.Texts?>(null, expectation) { value = ModelExpectationText.texts(expectation) }
    val t = texts ?: return
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(t.title) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()).testTag("model_expectation_text"),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                t.lines.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                modifier = Modifier.heightIn(min = 48.dp).testTag("model_expectation_confirm"),
                shapes = ButtonDefaults.shapes(),
            ) { Text(t.confirm) }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = 48.dp),
                shapes = ButtonDefaults.shapes(),
            ) { Text(stringResource(Res.string.action_cancel)) }
        },
        shape = MaterialTheme.shapes.extraLarge,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    )
}
