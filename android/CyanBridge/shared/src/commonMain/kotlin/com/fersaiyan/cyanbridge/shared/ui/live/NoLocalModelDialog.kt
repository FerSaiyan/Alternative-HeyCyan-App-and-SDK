package com.fersaiyan.cyanbridge.shared.ui.live

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.fersaiyan.cyanbridge.shared.generated.resources.Res
import com.fersaiyan.cyanbridge.shared.generated.resources.no_local_model_body
import com.fersaiyan.cyanbridge.shared.generated.resources.no_local_model_download
import com.fersaiyan.cyanbridge.shared.generated.resources.no_local_model_later
import com.fersaiyan.cyanbridge.shared.generated.resources.no_local_model_start_live
import com.fersaiyan.cyanbridge.shared.generated.resources.no_local_model_title
import org.jetbrains.compose.resources.stringResource

/**
 * Local Models is selected but no model is downloaded (NoLocalModelNotice): download the recommended one, start
 * Gemini Live, or later.
 * [sizeGb] is the recommended model's download size, already formatted for the locale ("2.6").
 */
@Composable
fun NoLocalModelDialog(
    sizeGb: String,
    onDownload: () -> Unit,
    onStartLive: () -> Unit,
    onLater: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onLater,
        modifier = Modifier.testTag("no_local_model"),
        title = { Text(stringResource(Res.string.no_local_model_title)) },
        text = { Text(stringResource(Res.string.no_local_model_body, sizeGb)) },
        // Three choices: stacked, the download first.
        confirmButton = {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
                TextButton(onClick = onDownload, modifier = Modifier.testTag("no_local_model_download")) {
                    Text(stringResource(Res.string.no_local_model_download))
                }
                TextButton(onClick = onStartLive, modifier = Modifier.testTag("no_local_model_start_live")) {
                    Text(stringResource(Res.string.no_local_model_start_live))
                }
                TextButton(onClick = onLater, modifier = Modifier.testTag("no_local_model_later")) {
                    Text(stringResource(Res.string.no_local_model_later))
                }
            }
        },
    )
}
