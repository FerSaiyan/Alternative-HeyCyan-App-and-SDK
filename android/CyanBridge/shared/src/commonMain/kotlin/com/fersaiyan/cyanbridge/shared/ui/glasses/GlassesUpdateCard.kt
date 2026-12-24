package com.fersaiyan.cyanbridge.shared.ui.glasses

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareBatteryRule
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.glasses.GlassesUpdateBatteryUiState
import com.fersaiyan.cyanbridge.shared.glasses.GlassesUpdateProblem
import com.fersaiyan.cyanbridge.shared.glasses.GlassesUpdateStep
import com.fersaiyan.cyanbridge.shared.glasses.GlassesUpdateUiState
import com.fersaiyan.cyanbridge.shared.ui.components.CyanBridgeTransferProgress
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource

/** How long "Done" stays before the card closes itself. */
private const val DONE_VISIBLE_MS = 4_000L

/**
 * A running glasses firmware update, under the status card like the model and media cards. Screen readers hear each
 * new step, not every percent.
 */
@Composable
internal fun GlassesUpdateCard(
    state: GlassesUpdateUiState,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
) {
    if (state.step == GlassesUpdateStep.DONE) {
        LaunchedEffect(Unit) {
            delay(DONE_VISIBLE_MS)
            onDismiss()
        }
    }
    val failed = state.step == GlassesUpdateStep.FAILED
    UpdateCardFrame(tag = "glasses_update_card", error = failed, title = stringResource(Res.string.glasses_update_title)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PhasePill(
                stringResource(stepLabel(state.step)),
                error = failed,
                modifier = Modifier.weight(1f, fill = false).announced().testTag("glasses_update_step"),
            )
            state.percent?.let { Text("$it%", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold) }
        }
        state.part?.let { Text(stringResource(Res.string.glasses_update_part, it), style = MaterialTheme.typography.bodySmall) }
        val done = state.downloadedBytes
        val total = state.totalBytes
        if (done != null && total != null) {
            Text(stringResource(Res.string.model_setup_size_of, sizeText(done), sizeText(total)), style = MaterialTheme.typography.bodySmall)
        }
        if (state.step.isRunning) CyanBridgeTransferProgress(progress = state.percent?.let { it / 100f })
        Text(explanation(state), modifier = Modifier.announced(), style = MaterialTheme.typography.bodySmall)
        when {
            state.step.isRunning && state.canCancel -> CardButton(stringResource(Res.string.action_cancel), "glasses_update_cancel", onCancel)
            failed || state.step == GlassesUpdateStep.UNCONFIRMED ->
                CardButton(stringResource(Res.string.action_close), "glasses_update_close", onDismiss)
        }
    }
}

/** A found update that waits for the glasses battery. */
@Composable
internal fun GlassesUpdateBatteryCard(state: GlassesUpdateBatteryUiState, onLater: () -> Unit) {
    UpdateCardFrame(tag = "glasses_update_battery_card", title = stringResource(Res.string.glasses_update_ready)) {
        Text(batteryText(state.percent), modifier = Modifier.testTag("glasses_update_battery"), style = MaterialTheme.typography.bodyMedium)
        CardButton(stringResource(Res.string.glasses_update_later), "glasses_update_later", onLater)
    }
}

@Composable
private fun UpdateCardFrame(tag: String, title: String, error: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().testTag(tag),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(
            containerColor = if (error) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.tertiaryContainer,
            contentColor = if (error) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onTertiaryContainer,
        ),
    ) {
        Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            content()
        }
    }
}

@Composable
private fun ColumnScope.CardButton(label: String, tag: String, onClick: () -> Unit) {
    TextButton(
        onClick = onClick,
        modifier = Modifier.align(Alignment.End).heightIn(min = 48.dp).testTag(tag),
        // The card's own text colour: the default is too weak on these containers.
        colors = ButtonDefaults.textButtonColors(contentColor = LocalContentColor.current),
        shapes = ButtonDefaults.shapes(),
    ) { Text(label) }
}

private fun Modifier.announced() = semantics { liveRegion = LiveRegionMode.Polite }

private fun stepLabel(step: GlassesUpdateStep) = when (step) {
    GlassesUpdateStep.PREPARING -> Res.string.glasses_update_preparing
    GlassesUpdateStep.DOWNLOADING -> Res.string.glasses_update_downloading
    GlassesUpdateStep.SENDING -> Res.string.glasses_update_sending
    GlassesUpdateStep.INSTALLING -> Res.string.glasses_update_installing
    GlassesUpdateStep.CHECKING -> Res.string.glasses_update_checking
    GlassesUpdateStep.STOPPING -> Res.string.glasses_update_stopping
    GlassesUpdateStep.DONE -> Res.string.glasses_update_done
    GlassesUpdateStep.UNCONFIRMED -> Res.string.glasses_update_unconfirmed
    GlassesUpdateStep.FAILED -> Res.string.glasses_update_failed
}

@Composable
private fun explanation(state: GlassesUpdateUiState): String = when (state.step) {
    GlassesUpdateStep.INSTALLING -> state.installMinutes?.let { stringResource(Res.string.glasses_update_installing_minutes, it) }
        ?: stringResource(Res.string.glasses_update_keep_close)
    GlassesUpdateStep.DONE -> stringResource(Res.string.glasses_update_done_detail)
    GlassesUpdateStep.UNCONFIRMED -> stringResource(Res.string.glasses_update_unconfirmed_detail)
    GlassesUpdateStep.FAILED -> when (state.problem) {
        GlassesUpdateProblem.BATTERY -> batteryText(state.batteryPercent)
        GlassesUpdateProblem.DOWNLOAD -> stringResource(Res.string.glasses_update_failed_download)
        GlassesUpdateProblem.WIFI_OFF -> stringResource(Res.string.glasses_update_failed_wifi_off)
        GlassesUpdateProblem.WIFI -> stringResource(Res.string.glasses_update_failed_wifi)
        GlassesUpdateProblem.BLUETOOTH -> stringResource(Res.string.glasses_update_failed_bluetooth)
        GlassesUpdateProblem.OTHER -> state.detail ?: stringResource(Res.string.glasses_update_failed_other)
    }
    else -> stringResource(Res.string.glasses_update_keep_close)
}

@Composable
private fun batteryText(percent: Int?): String {
    val minimum = "${FirmwareBatteryRule.MIN_PERCENT}%"
    return if (percent == null) {
        stringResource(Res.string.glasses_update_battery_unknown, minimum)
    } else {
        stringResource(Res.string.glasses_update_battery_low, minimum, "$percent%")
    }
}
