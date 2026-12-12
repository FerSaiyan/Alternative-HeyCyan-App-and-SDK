package com.fersaiyan.cyanbridge.shared.ui.localmodels

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.localmodels.FreeCloudFallback
import com.fersaiyan.cyanbridge.shared.localmodels.ModelExpectation
import com.fersaiyan.cyanbridge.shared.localmodels.SpeedWarning
import com.fersaiyan.cyanbridge.shared.localmodels.WeakPhone
import com.fersaiyan.cyanbridge.shared.ui.components.DialogActionRole
import com.fersaiyan.cyanbridge.shared.ui.components.DialogActionSpec
import com.fersaiyan.cyanbridge.shared.ui.components.DialogActions
import org.jetbrains.compose.resources.stringResource

/**
 * Setup's speed warning ([SpeedWarning], owner 2026-12-11), in place of [ModelExpectationDialog] when a voice or a
 * photo answer would take over 10 s: free cloud AI first, or the on-phone AI only (the weak-phone choice). The
 * download goes ahead with either answer; back or a tap outside closes it without an answer.
 */
@Composable
fun SpeedWarningDialog(
    expectation: ModelExpectation,
    onCloudFirst: () -> Unit,
    onLocalOnly: () -> Unit,
    onDismiss: () -> Unit,
) {
    val voiceMs = expectation.voiceMs ?: return
    // No photo time (a text-only model): the voice time stands in, as the body names both.
    val photoMs = expectation.photoMs ?: voiceMs
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Outlined.Speed, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
        title = { Text(stringResource(Res.string.speed_warning_title), textAlign = TextAlign.Center) },
        text = {
            Text(
                stringResource(
                    Res.string.speed_warning_body,
                    WeakPhone.voiceSeconds(voiceMs),
                    WeakPhone.photoSeconds(photoMs),
                    FreeCloudFallback.DAILY_FREE_QUESTIONS,
                ),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.verticalScroll(rememberScrollState()).testTag("speed_warning_text"),
            )
        },
        // Both answers are full-width (DialogActions stacks long labels): filled main choice, outlined other.
        confirmButton = {
            DialogActions(
                listOf(
                    DialogActionSpec(stringResource(Res.string.speed_warning_use_cloud), DialogActionRole.PRIMARY, onCloudFirst),
                    DialogActionSpec(stringResource(Res.string.speed_warning_use_local), DialogActionRole.SECONDARY, onLocalOnly),
                ),
            )
        },
        shape = MaterialTheme.shapes.extraLarge,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    )
}
