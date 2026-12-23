package com.fersaiyan.cyanbridge.shared.ui.plugins.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.platform.VisualDiaryHost
import com.fersaiyan.cyanbridge.shared.plugins.settings.VisualDiarySettingsViewModel
import org.jetbrains.compose.resources.stringResource

/** Visual Diary where the app keeps the schedule itself (iPhone): it says that the time is approximate and what goes first. */
@Composable
fun VisualDiarySettingsScreen(viewModel: VisualDiarySettingsViewModel, diary: VisualDiaryHost, onBack: () -> Unit) {
    val state = viewModel.state
    val status by diary.status.collectAsState()
    PluginSettingsScaffold(
        title = stringResource(Res.string.compose_plugin_settings_title, stringResource(Res.string.ios_more_diary_name)),
        onBack = onBack,
    ) {
        PluginSettingsCard {
            PluginSwitchRow(stringResource(Res.string.ios_more_diary_enabled), state.enabled, onCheckedChange = {
                viewModel.onEnabledChange(it)
                diary.settingsChanged()
            })
            Text(status, style = MaterialTheme.typography.bodyMedium)
        }
        PluginSettingsCard {
            PluginFieldLabel(stringResource(Res.string.ios_more_diary_interval))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                VisualDiarySettingsViewModel.INTERVALS.forEach { minutes ->
                    PluginFilterChip(
                        selected = state.intervalMinutes == minutes,
                        onClick = {
                            viewModel.onIntervalSelected(minutes)
                            diary.settingsChanged()
                        },
                        label = stringResource(Res.string.ios_more_diary_minutes, minutes.toString()),
                    )
                }
            }
            Note(stringResource(Res.string.ios_more_diary_honest))
        }
        PluginSettingsCard {
            Button(onClick = diary::takeNow, modifier = Modifier.fillMaxWidth(), shapes = ButtonDefaults.shapes()) {
                Text(stringResource(Res.string.ios_more_diary_now))
            }
            Note(stringResource(Res.string.ios_more_diary_private))
            OutlinedTextField(
                value = state.customPrompt,
                onValueChange = viewModel::onCustomPromptChange,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(Res.string.ios_more_diary_prompt)) },
                minLines = 2,
                maxLines = 6,
            )
        }
    }
}

@Composable
private fun Note(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
