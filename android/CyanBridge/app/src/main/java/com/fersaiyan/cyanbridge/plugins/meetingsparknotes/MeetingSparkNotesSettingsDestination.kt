package com.fersaiyan.cyanbridge.plugins.meetingsparknotes

import androidx.compose.material3.ButtonDefaults
import com.fersaiyan.cyanbridge.plugins.NativePluginPermissions
import com.fersaiyan.cyanbridge.ui.nav.NavScreen
import android.os.Bundle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.ai.router.MediaInferenceRoutingPolicy
import com.fersaiyan.cyanbridge.ai.transcription.parakeet.ParakeetModels
import com.fersaiyan.cyanbridge.ai.vision.ImageQuestionPreferences
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
import com.fersaiyan.cyanbridge.plugins.settings.PluginCustomInstructionsCard
import com.fersaiyan.cyanbridge.plugins.settings.PluginFilterChip
import com.fersaiyan.cyanbridge.plugins.settings.PluginSettingsCard
import com.fersaiyan.cyanbridge.plugins.settings.PluginSettingsScaffold
import com.fersaiyan.cyanbridge.plugins.settings.PluginSettingsSectionTitle
import com.fersaiyan.cyanbridge.plugins.settings.PluginSwitchRow
import com.fersaiyan.cyanbridge.plugins.settings.nativePluginViewModel
import com.fersaiyan.cyanbridge.shared.plugins.NativePluginIds
import com.fersaiyan.cyanbridge.shared.plugins.settings.MeetingSparkNotesSettingsViewModel
import com.fersaiyan.cyanbridge.shared.prefs.PluginPrefs.MeetingSparkNotes
import com.fersaiyan.cyanbridge.ui.NativePluginShortcutPreference
import com.fersaiyan.cyanbridge.plugins.speech.proSpeechChoice
import com.fersaiyan.cyanbridge.shared.ui.plugins.settings.ProSpeechChoice
import com.fersaiyan.cyanbridge.shared.ui.plugins.settings.ProSpeechToTextSection
import com.fersaiyan.cyanbridge.shared.ui.plugins.settings.proSpeechEngineName

class MeetingSparkNotesSettingsDestination : NavScreen() {

    internal val viewModel by nativePluginViewModel(MeetingSparkNotes) { store, catalog, host ->
        val app = applicationContext
        MeetingSparkNotesSettingsViewModel(
            store, catalog, host,
            summarizeCurrentMeeting = { MeetingNotesWorker.enqueue(app) },
            transcriberLabel = { meetingTranscriberLabel(app) },
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val proSpeech = androidx.compose.runtime.remember { proSpeechChoice(this) }
            MeetingSparkNotesSettingsScreen(viewModel, onBack = ::finish, proSpeech = proSpeech)
        }
    }
}

private val styleOptions = listOf("concise", "detailed", "action_focused")

@Composable
fun MeetingSparkNotesSettingsScreen(
    viewModel: MeetingSparkNotesSettingsViewModel,
    onBack: () -> Unit,
    /** Pro: the cloud speech-to-text choice (null: not shown). */
    proSpeech: ProSpeechChoice? = null,
) {
    val switchContext = androidx.compose.ui.platform.LocalContext.current
    val state = viewModel.state
    PluginSettingsScaffold(
        title = stringResource(R.string.compose_plugin_settings_title, stringResource(R.string.compose_plugin_name_meeting_spark_notes)),
        onBack = onBack,
    ) {
        // Section: General
        PluginSettingsSectionTitle(stringResource(R.string.compose_general))
        PluginSettingsCard {
            PluginSwitchRow(
                label = stringResource(R.string.compose_meeting_enabled),
                checked = state.enabled,
                onCheckedChange = { on -> NativePluginPermissions.onSwitch(switchContext, NativePluginIds.MEETING_SPARK_NOTES, on, viewModel::onEnabledChange) },
            )
            Spacer(modifier = Modifier.height(8.dp))
            PluginNote(stringResource(R.string.compose_meeting_saved_where))
            val context = androidx.compose.ui.platform.LocalContext.current
            val transcriber = if (proSpeech != null) {
                // Pro: the chosen model, and where Parakeet runs (this phone when installed, else the cloud).
                val plan = remember(proSpeech.selected) { MeetingTranscriber.proPlan(context.applicationContext) }
                stringResource(R.string.compose_meeting_transcriber, proSpeechEngineName(plan.label, plan.parakeetOnPhone))
            } else {
                remember { viewModel.transcriberLabel() }
            }
            androidx.compose.runtime.LaunchedEffect(state.enabled, state.labelSpeakers) {
                MeetingTranscriber.prefetchSpeakerModel(context.applicationContext)
            }
            if (transcriber.isNotBlank()) PluginNote(transcriber)
        }

        // Section: Speech-to-text (Pro)
        proSpeech?.let { ProSpeechToTextSection(it, meetings = true) }

        ParakeetProcessorsSection()

        // Section: when a recording ends
        PluginSettingsSectionTitle(stringResource(R.string.compose_meeting_when_ends))
        PluginSettingsCard {
            PluginSwitchRow(
                label = stringResource(R.string.compose_meeting_auto_process),
                checked = state.autoProcess,
                onCheckedChange = viewModel::onAutoProcessChange,
            )
            PluginNote(stringResource(R.string.compose_meeting_auto_process_note))
        }

        // Section: transcript
        PluginSettingsSectionTitle(stringResource(R.string.compose_meeting_transcript))
        PluginSettingsCard {
            PluginSwitchRow(
                label = stringResource(R.string.compose_meeting_label_speakers),
                checked = state.labelSpeakers,
                onCheckedChange = viewModel::onLabelSpeakersChange,
            )
            PluginNote(stringResource(R.string.compose_meeting_label_speakers_note))
            Spacer(modifier = Modifier.height(8.dp))
            PluginSwitchRow(
                label = stringResource(R.string.compose_meeting_timestamps),
                checked = state.includeTimestamps,
                onCheckedChange = viewModel::onTimestampsChange,
            )
        }

        PluginSettingsSectionTitle(stringResource(R.string.compose_glasses_tab))
        NativePluginShortcutPreference(
            pluginId = NativePluginIds.MEETING_SPARK_NOTES,
            pluginTitle = stringResource(R.string.compose_plugin_name_meeting_spark_notes),
        )

        // Section: Summary Style
        PluginSettingsSectionTitle(stringResource(R.string.compose_summary_style))
        PluginSettingsCard {
            Text(
                stringResource(R.string.compose_summary_style_description),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                styleOptions.forEach { style ->
                    PluginFilterChip(
                        selected = state.summaryStyle == style,
                        onClick = { viewModel.onSummaryStyleSelected(style) },
                        label = stringResource(
                            when (style) {
                                "concise" -> R.string.compose_summary_style_concise
                                "detailed" -> R.string.compose_summary_style_detailed
                                else -> R.string.compose_summary_style_action_focused
                            },
                        ),
                    )
                }
            }
        }

        // Section: Content Options
        PluginSettingsSectionTitle(stringResource(R.string.compose_content_options))
        PluginSettingsCard {
            PluginSwitchRow(
                label = stringResource(R.string.compose_include_participants),
                checked = state.includeParticipants,
                onCheckedChange = viewModel::onIncludeParticipantsChange,
            )

            Spacer(modifier = Modifier.height(8.dp))

            PluginSwitchRow(
                label = stringResource(R.string.compose_include_action_items),
                checked = state.includeActionItems,
                onCheckedChange = viewModel::onIncludeActionItemsChange,
            )
        }

        // Section: Custom Instructions
        PluginSettingsSectionTitle(stringResource(R.string.compose_custom_instructions))
        PluginCustomInstructionsCard(
            description = stringResource(R.string.compose_meeting_instructions_description),
            label = stringResource(R.string.compose_meeting_instructions),
            placeholder = stringResource(R.string.compose_meeting_hint),
            value = state.customPrompt,
            maxLength = MeetingSparkNotesSettingsViewModel.MAX_CUSTOM_PROMPT_LENGTH,
            minLines = 3,
            maxLines = 6,
            onValueChange = viewModel::onCustomPromptChange,
        )

        // Section: Actions
        PluginSettingsSectionTitle(stringResource(R.string.compose_actions))
        PluginSettingsCard {
            Button(
                onClick = viewModel::onSummarizeCurrentMeeting,
                modifier = Modifier.fillMaxWidth(),
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.compose_summarize_current_meeting))
            }
        }

        Spacer(modifier = Modifier.height(32.dp))
    }
}

/**
 * On a phone with a Parakeet NPU build: which encoder files to keep (NPU with a CPU backup, NPU only, CPU only).
 * Hidden when meetings aren't transcribed by Parakeet here or the phone has no NPU build (it then uses the CPU).
 */
@Composable
private fun ParakeetProcessorsSection() {
    val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
    val shown = remember { parakeetTranscribes(context) && ParakeetModels.hasNpuBuild(context) }
    if (!shown) return
    val (npuBytes, cpuBytes, decoderBytes) = remember { ParakeetModels.sizes(context) }
    var choice by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(ParakeetModels.processors(context)) }
    fun size(bytes: Long) = android.text.format.Formatter.formatShortFileSize(context, bytes + decoderBytes)
    PluginSettingsSectionTitle(stringResource(R.string.compose_meeting_processor_title))
    PluginSettingsCard {
        androidx.compose.foundation.layout.Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(
                ParakeetModels.Processors.NPU_WITH_CPU_BACKUP to stringResource(R.string.compose_meeting_processor_npu_backup, size(npuBytes + cpuBytes)),
                ParakeetModels.Processors.NPU_ONLY to stringResource(R.string.compose_meeting_processor_npu_only, size(npuBytes)),
                ParakeetModels.Processors.CPU_ONLY to stringResource(R.string.compose_meeting_processor_cpu_only, size(cpuBytes)),
            ).forEach { (option, label) ->
                PluginFilterChip(
                    selected = choice == option,
                    onClick = {
                        if (choice != option) {
                            choice = option
                            ParakeetModels.setProcessors(context, option)
                        }
                    },
                    label = label,
                )
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        PluginNote(stringResource(R.string.compose_meeting_processor_note))
        if (choice == ParakeetModels.Processors.NPU_WITH_CPU_BACKUP) {
            val ready = remember(choice) { ParakeetModels.cpuBackupInstalled(context) }
            PluginNote(stringResource(if (ready) R.string.compose_meeting_processor_backup_ready else R.string.compose_meeting_processor_backup_pending))
        }
    }
}

/** Whether this phone's meetings in the app language go to Parakeet (local transcription, supported language). */
private fun parakeetTranscribes(context: android.content.Context): Boolean {
    if (MediaInferenceRoutingPolicy.resolve(context) != AgentProviderType.LOCAL_AGENT) return false
    val language = ImageQuestionPreferences.get(context).appLanguageTag.ifBlank { java.util.Locale.getDefault().toLanguageTag() }
    return ParakeetModels.supports(language)
}

@Composable
private fun PluginNote(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/**
 * Which transcriber this phone uses for meetings ([MeetingTranscriber]), for the settings screen: Parakeet for its
 * languages on Local (downloaded on first use) and, once installed, with Tasker; else Gemma (Local) or the cloud. On Pro
 * the screen names the chosen speech-to-text model instead ([MeetingTranscriber.proPlan]).
 */
internal fun meetingTranscriberLabel(context: android.content.Context): String {
    val local = MediaInferenceRoutingPolicy.resolve(context) == AgentProviderType.LOCAL_AGENT
    val language = ImageQuestionPreferences.get(context).appLanguageTag.ifBlank { java.util.Locale.getDefault().toLanguageTag() }
    val what = when {
        ParakeetModels.supports(language) && (local || ParakeetModels.isInstalled(context)) ->
            context.getString(R.string.compose_meeting_transcriber_parakeet, ParakeetModels.plan(context).encoder.name)
        local -> context.getString(R.string.compose_meeting_transcriber_gemma)
        else -> context.getString(R.string.compose_meeting_transcriber_cloud)
    }
    return context.getString(R.string.compose_meeting_transcriber, what)
}
