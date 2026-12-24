package com.fersaiyan.cyanbridge.shared.ui.glasses

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.HighQuality
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.NetworkCheck
import androidx.compose.material.icons.outlined.SmartDisplay
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.generated.resources.Res
import com.fersaiyan.cyanbridge.shared.glasses.LiveQualitySupport
import com.fersaiyan.cyanbridge.shared.glasses.LiveQualityUiState
import com.fersaiyan.cyanbridge.shared.media.rtsp.LiveVideoProfile
import com.fersaiyan.cyanbridge.shared.ui.theme.LocalReducedMotion
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

private class QualityPreset(
    val profile: LiveVideoProfile?,
    val name: StringResource,
    val hint: StringResource,
    val icon: ImageVector,
    val tag: String,
)

private val presets = listOf(
    QualityPreset(null, Res.string.live_quality_default, Res.string.live_quality_default_hint, Icons.Outlined.SmartDisplay, "default"),
    QualityPreset(LiveVideoProfile.STEADY, Res.string.live_quality_steady, Res.string.live_quality_steady_hint, Icons.Outlined.NetworkCheck, "steady"),
    QualityPreset(LiveVideoProfile.BALANCED, Res.string.live_quality_balanced, Res.string.live_quality_balanced_hint, Icons.Outlined.Tune, "balanced"),
    QualityPreset(LiveVideoProfile.SHARP, Res.string.live_quality_sharp, Res.string.live_quality_sharp_hint, Icons.Outlined.HighQuality, "sharp"),
)

/** Collapsible live stream quality: presets, then size, frame rate and bitrate one by one. */
@Composable
internal fun LiveStreamQualityCard(
    state: LiveQualityUiState,
    onSelect: (LiveVideoProfile?) -> Unit,
    modifier: Modifier = Modifier,
    initiallyExpanded: Boolean = false,
) {
    var expanded by rememberSaveable { mutableStateOf(initiallyExpanded) }
    Card(
        modifier = modifier.fillMaxWidth().testTag("live_quality_card"),
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        QualityHeader(state, expanded, onToggle = { expanded = !expanded })
        AnimatedVisibility(
            visible = expanded,
            enter = fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()) +
                expandVertically(MaterialTheme.motionScheme.defaultSpatialSpec()),
            exit = fadeOut(MaterialTheme.motionScheme.defaultEffectsSpec()) +
                shrinkVertically(MaterialTheme.motionScheme.defaultSpatialSpec()),
        ) {
            Column(
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                PresetGrid(state.selected, onSelect)
                FineTune(state, onSelect)
                QualityStatus(state)
            }
        }
    }
}

@Composable
private fun QualityHeader(state: LiveQualityUiState, expanded: Boolean, onToggle: () -> Unit) {
    val turn by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
    )
    val name = stringResource(
        presets.firstOrNull { it.profile == state.selected }?.name ?: Res.string.live_quality_custom,
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(
                role = Role.Button,
                onClickLabel = stringResource(
                    if (expanded) Res.string.live_quality_collapse else Res.string.live_quality_expand,
                ),
                onClick = onToggle,
            )
            .heightIn(min = 72.dp)
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .testTag("live_quality_toggle"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Surface(
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ) {
            Icon(Icons.Outlined.Tune, contentDescription = null, modifier = Modifier.padding(10.dp).size(24.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(Res.string.live_quality_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                ) {
                    Text(
                        stringResource(Res.string.live_quality_debug),
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
            Text(
                text = state.selected?.let { "$name · ${it.summary()}" } ?: name,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            Icons.Outlined.ExpandMore,
            contentDescription = null,
            modifier = Modifier.rotate(if (LocalReducedMotion.current) (if (expanded) 180f else 0f) else turn),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun PresetGrid(selected: LiveVideoProfile?, onSelect: (LiveVideoProfile?) -> Unit) {
    Column(modifier = Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        presets.chunked(2).forEach { row ->
            Row(modifier = Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { preset ->
                    PresetTile(
                        preset = preset,
                        selected = preset.profile == selected,
                        onClick = { onSelect(preset.profile) },
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    )
                }
            }
        }
    }
}

@Composable
private fun PresetTile(preset: QualityPreset, selected: Boolean, onClick: () -> Unit, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val container by animateColorAsState(
        if (selected) colors.primaryContainer else colors.surface,
        MaterialTheme.motionScheme.defaultEffectsSpec(),
    )
    val content = if (selected) colors.onPrimaryContainer else colors.onSurface
    val secondary = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant
    Surface(
        modifier = modifier
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .testTag("live_quality_${preset.tag}"),
        shape = MaterialTheme.shapes.large,
        color = container,
        contentColor = content,
        border = BorderStroke(if (selected) 2.dp else 1.dp, if (selected) colors.primary else colors.outlineVariant),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Icon(preset.icon, contentDescription = null, modifier = Modifier.size(22.dp), tint = if (selected) content else colors.primary)
                if (selected) Icon(Icons.Outlined.CheckCircle, contentDescription = null, modifier = Modifier.size(20.dp))
            }
            Text(stringResource(preset.name), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Text(stringResource(preset.hint), style = MaterialTheme.typography.bodySmall, color = secondary)
            preset.profile?.let {
                Text(it.summary(), style = MaterialTheme.typography.labelSmall, color = secondary)
            }
        }
    }
}

@Composable
private fun FineTune(state: LiveQualityUiState, onSelect: (LiveVideoProfile?) -> Unit) {
    // Without a choice, start from what the glasses stream now.
    val base = state.selected ?: state.active ?: LiveVideoProfile.BALANCED
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                stringResource(Res.string.live_quality_fine_tune),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            QualitySlider(
                label = stringResource(Res.string.live_quality_resolution),
                values = LiveVideoProfile.SIZES,
                value = base.width to base.height,
                format = { (width, height) -> stringResource(Res.string.live_quality_size_value, width, height) },
                distance = { a, b -> kotlin.math.abs(a.first - b.first) },
                onValue = { onSelect(base.with(size = it)) },
                tag = "live_quality_resolution",
            )
            QualitySlider(
                label = stringResource(Res.string.live_quality_frame_rate),
                values = LiveVideoProfile.FRAME_RATES,
                value = base.fps,
                format = { stringResource(Res.string.live_quality_fps_value, it) },
                distance = { a, b -> kotlin.math.abs(a - b) },
                onValue = { onSelect(base.with(fps = it)) },
                tag = "live_quality_fps",
            )
            QualitySlider(
                label = stringResource(Res.string.live_quality_bitrate),
                values = LiveVideoProfile.BITRATES_BPS,
                value = base.bitrateBps,
                format = { bitrateText(it / 1_000) },
                distance = { a, b -> kotlin.math.abs(a - b) },
                onValue = { onSelect(base.with(bitrateBps = it)) },
                tag = "live_quality_bitrate",
            )
            val limit = base.with(bitrateBps = LiveVideoProfile.MAX_BITRATE_BPS).bitrateBps
            if (limit < LiveVideoProfile.MAX_BITRATE_BPS) {
                Text(
                    stringResource(Res.string.live_quality_bitrate_limit, bitrateText(limit / 1_000)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            LoadMeter(base.bitrateBps)
        }
    }
}

/** A stepped slider over [values]; the choice is sent when the finger lifts, as each one reopens the video. */
@Composable
private fun <T> QualitySlider(
    label: String,
    values: List<T>,
    value: T,
    format: @Composable (T) -> String,
    distance: (T, T) -> Int,
    onValue: (T) -> Unit,
    tag: String,
) {
    val current = values.indices.minBy { distance(values[it], value) }
    var index by remember(current, value) { mutableIntStateOf(current) }
    val text = format(if (index == current) value else values[index])
    Column(modifier = Modifier.padding(top = 8.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(text, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
        }
        Slider(
            value = index.toFloat(),
            onValueChange = { index = it.roundToInt() },
            onValueChangeFinished = {
                if (values[index] != value) {
                    onValue(values[index])
                    // The glasses' limits may lower the choice back to the current one.
                    index = current
                }
            },
            valueRange = 0f..values.lastIndex.toFloat(),
            steps = values.size - 2,
            modifier = Modifier
                .fillMaxWidth()
                .semantics {
                    contentDescription = label
                    stateDescription = text
                }
                .testTag(tag),
        )
    }
}

/** The bitrate next to the glasses' original 1.5 Mbit/s, which is what crowds out Bluetooth audio. */
@Composable
private fun LoadMeter(bitrateBps: Int) {
    val load = bitrateBps.toFloat() / LiveVideoProfile.MAX_BITRATE_BPS
    val shown by animateFloatAsState(load, MaterialTheme.motionScheme.defaultSpatialSpec())
    val color by animateColorAsState(
        when {
            load <= 0.35f -> MaterialTheme.colorScheme.primary
            load <= 0.67f -> MaterialTheme.colorScheme.tertiary
            else -> MaterialTheme.colorScheme.error
        },
        MaterialTheme.motionScheme.defaultEffectsSpec(),
    )
    Column(modifier = Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                stringResource(Res.string.live_quality_load),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                stringResource(Res.string.live_quality_load_value, (load * 100).roundToInt()),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.labelMedium,
                textAlign = TextAlign.End,
            )
        }
        LinearProgressIndicator(progress = { shown }, modifier = Modifier.fillMaxWidth(), color = color)
    }
}

@Composable
private fun QualityStatus(state: LiveQualityUiState) {
    val active = state.active
    val colors = MaterialTheme.colorScheme
    val (icon, text, tint) = when {
        state.support == LiveQualitySupport.UNSUPPORTED ->
            Triple(Icons.Outlined.WarningAmber, stringResource(Res.string.live_quality_status_unsupported), colors.error)
        active == null ->
            Triple(Icons.Outlined.Info, stringResource(Res.string.live_quality_status_unknown), colors.onSurfaceVariant)
        state.refused ->
            Triple(Icons.Outlined.WarningAmber, stringResource(Res.string.live_quality_status_refused, active.summary()), colors.error)
        else ->
            Triple(Icons.Outlined.NetworkCheck, stringResource(Res.string.live_quality_status_active, active.summary()), colors.primary)
    }
    Row(
        modifier = Modifier.fillMaxWidth().testTag("live_quality_status"),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp), tint = tint)
        Column {
            Text(text, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            state.measuredKbps?.takeIf { active != null }?.let {
                Text(
                    stringResource(Res.string.live_quality_status_measured, bitrateText(it)),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun LiveVideoProfile.summary(): String = listOf(
    stringResource(Res.string.live_quality_size_value, width, height),
    stringResource(Res.string.live_quality_fps_value, fps),
    bitrateText(bitrateBps / 1_000),
).joinToString(" · ")

@Composable
private fun bitrateText(kbps: Int): String =
    if (kbps < 1_000) stringResource(Res.string.live_quality_kbps_value, kbps)
    else stringResource(Res.string.live_quality_mbps_value, "${kbps / 1_000}.${kbps % 1_000 / 100}")
