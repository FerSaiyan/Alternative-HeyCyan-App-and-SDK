package com.fersaiyan.cyanbridge.shared.ui.onboarding

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import com.fersaiyan.cyanbridge.shared.analytics.UsageAnalytics
import com.fersaiyan.cyanbridge.shared.generated.resources.Res
import com.fersaiyan.cyanbridge.shared.generated.resources.analytics_share_body
import com.fersaiyan.cyanbridge.shared.generated.resources.analytics_share_no
import com.fersaiyan.cyanbridge.shared.generated.resources.analytics_share_title
import com.fersaiyan.cyanbridge.shared.generated.resources.analytics_share_yes
import org.jetbrains.compose.resources.stringResource

/**
 * The one question about anonymous analytics, on both apps: on the welcome card when setup starts, or once over the glasses
 * screen for people who agreed to the earlier, shorter text. A choice is required: tapping outside does not close it.
 */
@Composable
fun UsageSharingDialog(onChosen: (share: Boolean) -> Unit) {
    fun choose(share: Boolean) {
        UsageAnalytics.recorder?.choose(share)
        onChosen(share)
    }
    AlertDialog(
        onDismissRequest = {},
        title = { Text(stringResource(Res.string.analytics_share_title)) },
        text = { Text(stringResource(Res.string.analytics_share_body)) },
        confirmButton = {
            TextButton(onClick = { choose(true) }, shapes = ButtonDefaults.shapes()) { Text(stringResource(Res.string.analytics_share_yes)) }
        },
        dismissButton = {
            TextButton(onClick = { choose(false) }, shapes = ButtonDefaults.shapes()) { Text(stringResource(Res.string.analytics_share_no)) }
        },
    )
}
