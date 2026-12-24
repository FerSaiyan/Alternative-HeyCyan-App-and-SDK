package com.fersaiyan.cyanbridge.shared.ui.glasses

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.localmodels.ModelSetupFormat
import com.fersaiyan.cyanbridge.shared.localmodels.ModelSetupPhase
import com.fersaiyan.cyanbridge.shared.localmodels.ModelSetupStripUiState
import com.fersaiyan.cyanbridge.shared.ui.components.CyanBridgeTransferProgress
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource

/** How long "Ready" stays before the strip closes itself. */
private const val READY_VISIBLE_MS = 4_000L

/**
 * The local model's download and one-time optimization, under the glasses status card (like the media sync card):
 * phase, percent, MB of total, speed and time left; Optimizing has no byte progress, so an indeterminate bar and
 * "about N min"; Failed offers Retry; Ready closes itself after a few seconds.
 */
@Composable
internal fun ModelSetupCard(
    state: ModelSetupStripUiState,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    if (state.phase == ModelSetupPhase.READY) {
        LaunchedEffect(state.modelId) {
            delay(READY_VISIBLE_MS)
            onDismiss()
        }
    }
    val failed = state.phase == ModelSetupPhase.FAILED
    Card(
        modifier = Modifier.fillMaxWidth().testTag("model_setup_card"),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(
            containerColor = if (failed) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.tertiaryContainer,
            contentColor = if (failed) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onTertiaryContainer,
        ),
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                stringResource(Res.string.model_setup_title, state.modelName),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PhasePill(phaseLabel(state.phase), error = failed)
                state.percent?.takeIf { state.phase == ModelSetupPhase.DOWNLOADING }?.let {
                    Text("$it%", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                }
            }
            when (state.phase) {
                ModelSetupPhase.DOWNLOADING -> {
                    downloadDetail(state)?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    CyanBridgeTransferProgress(progress = state.percent?.let { it.coerceIn(0, 100) / 100f })
                    Text(
                        etaText(state.etaSeconds),
                        modifier = Modifier.testTag("model_setup_eta"),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                ModelSetupPhase.VERIFYING -> {
                    CyanBridgeTransferProgress(progress = null)
                    Text(stringResource(Res.string.model_setup_verifying_detail), style = MaterialTheme.typography.bodySmall)
                }
                ModelSetupPhase.PREPARING -> {
                    CyanBridgeTransferProgress(progress = null)
                    val minutes = state.prepareMinutes ?: 1
                    Text(
                        if (state.firstPreparation) {
                            stringResource(Res.string.model_setup_optimizing_detail, minutes)
                        } else {
                            stringResource(Res.string.model_setup_optimizing_detail_again, minutes)
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                ModelSetupPhase.FAILED -> Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(Res.string.model_setup_failed_detail),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp), shapes = ButtonDefaults.shapes()) {
                        Text(stringResource(Res.string.action_close))
                    }
                    if (state.canRetry) {
                        TextButton(
                            onClick = onRetry,
                            modifier = Modifier.heightIn(min = 48.dp).testTag("model_setup_retry"),
                            shapes = ButtonDefaults.shapes(),
                        ) {
                            Text(stringResource(Res.string.model_setup_retry))
                        }
                    }
                }
                ModelSetupPhase.READY -> Text(stringResource(Res.string.model_setup_ready_detail), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun phaseLabel(phase: ModelSetupPhase): String = stringResource(
    when (phase) {
        ModelSetupPhase.DOWNLOADING -> Res.string.model_setup_downloading
        ModelSetupPhase.VERIFYING -> Res.string.model_setup_verifying
        ModelSetupPhase.PREPARING -> Res.string.model_setup_optimizing
        ModelSetupPhase.FAILED -> Res.string.model_setup_failed
        ModelSetupPhase.READY -> Res.string.model_setup_ready
    },
)

@Composable
internal fun sizeText(bytes: Long): String {
    val (number, gb) = ModelSetupFormat.size(bytes)
    return stringResource(if (gb) Res.string.model_setup_gb else Res.string.model_setup_mb, number)
}

/** "1.2 GB of 2.6 GB · 4.3 MB/s" (each part only when known). */
@Composable
private fun downloadDetail(state: ModelSetupStripUiState): String? {
    val parts = mutableListOf<String>()
    val done = state.downloadedBytes
    val total = state.totalBytes
    if (done != null && total != null) {
        parts += stringResource(Res.string.model_setup_size_of, sizeText(done), sizeText(total))
    }
    state.bytesPerSecond?.takeIf { it > 0.0 }?.let {
        parts += stringResource(Res.string.model_setup_speed, ModelSetupFormat.rateMbPerS(it))
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

@Composable
private fun etaText(seconds: Long?): String = when {
    seconds == null -> stringResource(Res.string.model_setup_eta_estimating)
    seconds < 60 -> stringResource(Res.string.model_setup_eta_under_minute)
    seconds < 90 * 60 -> stringResource(Res.string.model_setup_eta_minutes, ((seconds + 59) / 60).toInt())
    else -> {
        val minutes = (seconds + 59) / 60
        stringResource(Res.string.model_setup_eta_hours, (minutes / 60).toInt(), (minutes % 60).toInt())
    }
}

@Composable
internal fun PhasePill(text: String, error: Boolean, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.tertiary,
        contentColor = if (error) MaterialTheme.colorScheme.onError else MaterialTheme.colorScheme.onTertiary,
        shape = MaterialTheme.shapes.large,
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
        )
    }
}
