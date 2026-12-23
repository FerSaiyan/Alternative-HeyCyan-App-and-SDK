package com.fersaiyan.cyanbridge.shared.ui.plugins.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.plugins.NativePluginIds
import com.fersaiyan.cyanbridge.shared.plugins.RemindMeList
import com.fersaiyan.cyanbridge.shared.plugins.settings.ErrandBrainSettingsViewModel
import com.fersaiyan.cyanbridge.shared.plugins.settings.HandsFreeTranslatorSettingsViewModel
import com.fersaiyan.cyanbridge.shared.plugins.settings.LiveCaptionRelaySettingsViewModel
import com.fersaiyan.cyanbridge.shared.plugins.settings.MeetingSparkNotesSettingsViewModel
import com.fersaiyan.cyanbridge.shared.plugins.walkingaid.WalkingAidMode
import com.fersaiyan.cyanbridge.shared.plugins.walkingaid.WalkingAidModelDownload
import com.fersaiyan.cyanbridge.shared.plugins.walkingaid.WalkingAidSettingsViewModel
import com.fersaiyan.cyanbridge.shared.plugins.walkingaid.WalkingAidVideoMode
import org.jetbrains.compose.resources.stringResource

/*
 * The native plugin settings screens, ported from the Android app (LiveCaptionRelaySettingsDestination,
 * HandsFreeTranslatorSettingsDestination, MeetingSparkNotesSettingsDestination, ErrandBrainSettingsDestination and the
 * Walking Aid screen) with the options a platform without Android's services, Parakeet, Clock app or model downloads
 * can run. Same texts, order and defaults.
 */

private val priorityOptions = listOf("low", "medium", "high", "urgent")
private val categoryOptions = listOf("personal", "work", "shopping", "health", "finance")
private val summaryStyleOptions = listOf("concise", "detailed", "action_focused")
private val walkingIntervalOptions = listOf(2, 3, 5, 10, 15, 30)

@Composable
private fun PluginNote(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}


@Composable
fun LiveCaptionRelaySettingsScreen(
    viewModel: LiveCaptionRelaySettingsViewModel,
    onBack: () -> Unit,
    onKeepRunningChange: (Boolean) -> Unit,
    onShortcutChanged: () -> Unit = {},
    voices: PluginVoicesUi? = null,
    onSetUpVoiceProfile: () -> Unit = {},
    /** Pro: the speech-to-text choice (null: not shown). */
    proSpeech: ProSpeechChoice? = null,
) {
    val state = viewModel.state
    val name = stringResource(Res.string.compose_plugin_name_live_caption_relay)
    PluginSettingsScaffold(title = stringResource(Res.string.compose_plugin_settings_title, name), onBack = onBack) {
        PluginSettingsSectionTitle(stringResource(Res.string.compose_general))
        PluginSettingsCard {
            PluginSwitchRow(stringResource(Res.string.compose_live_caption_enabled), state.enabled, viewModel::onEnabledChange)
            Spacer(modifier = Modifier.height(12.dp))
            KeepRunningRow(NativePluginIds.LIVE_CAPTION_RELAY, onKeepRunningChange)
        }

        PluginSettingsSectionTitle(stringResource(Res.string.compose_glasses_tab))
        NativePluginShortcutPreference(NativePluginIds.LIVE_CAPTION_RELAY, name, onShortcutChanged)

        PluginSettingsSectionTitle(stringResource(Res.string.compose_language))
        PluginSettingsCard {
            PluginFieldLabel(stringResource(Res.string.compose_source_language))
            Spacer(modifier = Modifier.height(8.dp))
            PluginLanguagePicker(state.sourceLanguage, viewModel::onSourceLanguageSelected)
            Spacer(modifier = Modifier.height(12.dp))
            PluginSwitchRow(stringResource(Res.string.compose_enable_translation), state.translationEnabled, viewModel::onTranslationEnabledChange)
            if (state.translationEnabled) {
                Spacer(modifier = Modifier.height(8.dp))
                PluginFieldLabel(stringResource(Res.string.compose_target_language))
                Spacer(modifier = Modifier.height(8.dp))
                PluginLanguagePicker(state.targetLanguage, viewModel::onTargetLanguageSelected)
            }
        }

        proSpeech?.let { ProSpeechToTextSection(it) }

        PluginVoicesCard(
            voices = voices,
            ownVoiceNote = stringResource(Res.string.captions_own_voice_note),
            onSetUpVoiceProfile = onSetUpVoiceProfile,
        )

        PluginSettingsSectionTitle(stringResource(Res.string.compose_custom_instructions))
        PluginCustomInstructionsCard(
            description = stringResource(Res.string.compose_caption_generation_description),
            label = stringResource(Res.string.compose_caption_instructions),
            placeholder = stringResource(Res.string.compose_caption_hint),
            value = state.customPrompt,
            maxLength = LiveCaptionRelaySettingsViewModel.MAX_CUSTOM_PROMPT_LENGTH,
            minLines = 2,
            maxLines = 4,
            onValueChange = viewModel::onCustomPromptChange,
        )

        PluginSettingsSectionTitle(stringResource(Res.string.compose_caption_history))
        PluginHistoryCard(
            maxHistoryLabel = stringResource(Res.string.compose_max_stored_captions, state.maxHistory),
            maxHistory = state.maxHistory,
            valueRange = 50f..500f,
            steps = 44,
            onMaxHistoryChange = viewModel::onMaxHistoryChange,
            onClearHistory = viewModel::onClearHistory,
        )
        Spacer(modifier = Modifier.height(32.dp))
    }
}

@Composable
fun HandsFreeTranslatorSettingsScreen(
    viewModel: HandsFreeTranslatorSettingsViewModel,
    onBack: () -> Unit,
    onKeepRunningChange: (Boolean) -> Unit,
    onShortcutChanged: () -> Unit = {},
    voices: PluginVoicesUi? = null,
    onSetUpVoiceProfile: () -> Unit = {},
    /** Pro: the speech-to-text choice (null: not shown). */
    proSpeech: ProSpeechChoice? = null,
) {
    val state = viewModel.state
    val name = stringResource(Res.string.compose_plugin_name_handsfree_translator)
    PluginSettingsScaffold(title = stringResource(Res.string.compose_plugin_settings_title, name), onBack = onBack) {
        PluginSettingsSectionTitle(stringResource(Res.string.compose_general))
        PluginSettingsCard {
            PluginSwitchRow(stringResource(Res.string.compose_handsfree_enabled), state.enabled, viewModel::onEnabledChange)
            Spacer(modifier = Modifier.height(12.dp))
            KeepRunningRow(NativePluginIds.HANDS_FREE_TRANSLATOR, onKeepRunningChange)
        }

        PluginSettingsSectionTitle(stringResource(Res.string.compose_glasses_tab))
        NativePluginShortcutPreference(NativePluginIds.HANDS_FREE_TRANSLATOR, name, onShortcutChanged)

        PluginSettingsSectionTitle(stringResource(Res.string.compose_language))
        PluginSettingsCard {
            PluginSwitchRow(stringResource(Res.string.compose_auto_detect_language), state.autoDetect, viewModel::onAutoDetectChange)
            if (!state.autoDetect) {
                Spacer(modifier = Modifier.height(12.dp))
                PluginFieldLabel(stringResource(Res.string.compose_source_language))
                Spacer(modifier = Modifier.height(8.dp))
                PluginLanguagePicker(state.sourceLanguage, viewModel::onSourceLanguageSelected)
            }
            Spacer(modifier = Modifier.height(12.dp))
            PluginFieldLabel(stringResource(Res.string.compose_target_language))
            Spacer(modifier = Modifier.height(8.dp))
            PluginLanguagePicker(state.targetLanguage, viewModel::onTargetLanguageSelected)
        }

        proSpeech?.let { ProSpeechToTextSection(it) }

        PluginVoicesCard(
            voices = voices,
            // Two-way translates the wearer's phrases too (for the other person); its row says how.
            ownVoiceNote = stringResource(Res.string.translator_own_voice_note).takeUnless { state.twoWay && voices?.twoWayBlocker == null },
            onSetUpVoiceProfile = onSetUpVoiceProfile,
            twoWay = {
                TwoWayConversationRow(checked = state.twoWay, blocker = voices?.twoWayBlocker, onCheckedChange = viewModel::onTwoWayChange)
            },
        )

        PluginSettingsSectionTitle(stringResource(Res.string.compose_output))
        PluginSettingsCard {
            PluginSwitchRow(stringResource(Res.string.compose_speak_translations), state.speakTranslation, viewModel::onSpeakTranslationChange)
        }

        PluginSettingsSectionTitle(stringResource(Res.string.compose_custom_instructions))
        PluginCustomInstructionsCard(
            description = stringResource(Res.string.compose_translation_instructions_description),
            label = stringResource(Res.string.compose_translation_instructions),
            placeholder = stringResource(Res.string.compose_translation_hint),
            value = state.customPrompt,
            maxLength = HandsFreeTranslatorSettingsViewModel.MAX_CUSTOM_PROMPT_LENGTH,
            minLines = 2,
            maxLines = 4,
            onValueChange = viewModel::onCustomPromptChange,
        )

        PluginSettingsSectionTitle(stringResource(Res.string.compose_translation_history))
        PluginHistoryCard(
            maxHistoryLabel = stringResource(Res.string.compose_max_stored_translations, state.maxHistory),
            maxHistory = state.maxHistory,
            valueRange = 50f..500f,
            steps = 44,
            onMaxHistoryChange = viewModel::onMaxHistoryChange,
            onClearHistory = viewModel::onClearHistory,
        )
        Spacer(modifier = Modifier.height(32.dp))
    }
}

/** Without Android's speaker model and Parakeet: no "Label who is speaking" or processor choice. */
@Composable
fun MeetingSparkNotesSettingsScreen(
    viewModel: MeetingSparkNotesSettingsViewModel,
    onBack: () -> Unit,
    onShortcutChanged: () -> Unit = {},
    /** Pro: the speech-to-text choice (null: not shown); [parakeetOnDevice]: Parakeet's files are on this device. */
    proSpeech: ProSpeechChoice? = null,
    parakeetOnDevice: Boolean = false,
) {
    val state = viewModel.state
    val name = stringResource(Res.string.compose_plugin_name_meeting_spark_notes)
    PluginSettingsScaffold(title = stringResource(Res.string.compose_plugin_settings_title, name), onBack = onBack) {
        PluginSettingsSectionTitle(stringResource(Res.string.compose_general))
        PluginSettingsCard {
            PluginSwitchRow(stringResource(Res.string.compose_meeting_enabled), state.enabled, viewModel::onEnabledChange)
            Spacer(modifier = Modifier.height(8.dp))
            PluginNote(stringResource(Res.string.compose_meeting_saved_where))
            val transcriber = if (proSpeech != null) {
                val (label, onDevice) = proSpeech.meetingEngine(com.fersaiyan.cyanbridge.shared.platform.platformLanguageTag(), parakeetOnDevice)
                stringResource(Res.string.compose_meeting_transcriber, proSpeechEngineName(label, onDevice))
            } else {
                remember { viewModel.transcriberLabel() }
            }
            if (transcriber.isNotBlank()) PluginNote(transcriber)
        }

        proSpeech?.let { ProSpeechToTextSection(it, meetings = true) }

        PluginSettingsSectionTitle(stringResource(Res.string.compose_meeting_when_ends))
        PluginSettingsCard {
            PluginSwitchRow(stringResource(Res.string.compose_meeting_auto_process), state.autoProcess, viewModel::onAutoProcessChange)
            PluginNote(stringResource(Res.string.compose_meeting_auto_process_note))
        }

        PluginSettingsSectionTitle(stringResource(Res.string.compose_meeting_transcript))
        PluginSettingsCard {
            PluginSwitchRow(stringResource(Res.string.compose_meeting_timestamps), state.includeTimestamps, viewModel::onTimestampsChange)
        }

        PluginSettingsSectionTitle(stringResource(Res.string.compose_glasses_tab))
        NativePluginShortcutPreference(NativePluginIds.MEETING_SPARK_NOTES, name, onShortcutChanged)

        PluginSettingsSectionTitle(stringResource(Res.string.compose_summary_style))
        PluginSettingsCard {
            PluginNote(stringResource(Res.string.compose_summary_style_description))
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                summaryStyleOptions.forEach { style ->
                    PluginFilterChip(
                        selected = state.summaryStyle == style,
                        onClick = { viewModel.onSummaryStyleSelected(style) },
                        label = stringResource(
                            when (style) {
                                "concise" -> Res.string.compose_summary_style_concise
                                "detailed" -> Res.string.compose_summary_style_detailed
                                else -> Res.string.compose_summary_style_action_focused
                            },
                        ),
                    )
                }
            }
        }

        PluginSettingsSectionTitle(stringResource(Res.string.compose_content_options))
        PluginSettingsCard {
            PluginSwitchRow(stringResource(Res.string.compose_include_participants), state.includeParticipants, viewModel::onIncludeParticipantsChange)
            Spacer(modifier = Modifier.height(8.dp))
            PluginSwitchRow(stringResource(Res.string.compose_include_action_items), state.includeActionItems, viewModel::onIncludeActionItemsChange)
        }

        PluginSettingsSectionTitle(stringResource(Res.string.compose_custom_instructions))
        PluginCustomInstructionsCard(
            description = stringResource(Res.string.compose_meeting_instructions_description),
            label = stringResource(Res.string.compose_meeting_instructions),
            placeholder = stringResource(Res.string.compose_meeting_hint),
            value = state.customPrompt,
            maxLength = MeetingSparkNotesSettingsViewModel.MAX_CUSTOM_PROMPT_LENGTH,
            minLines = 3,
            maxLines = 6,
            onValueChange = viewModel::onCustomPromptChange,
        )

        PluginSettingsSectionTitle(stringResource(Res.string.compose_actions))
        PluginSettingsCard {
            Button(onClick = viewModel::onSummarizeCurrentMeeting, modifier = Modifier.fillMaxWidth(), shapes = ButtonDefaults.shapes()) {
                Text(stringResource(Res.string.compose_summarize_current_meeting))
            }
        }
        Spacer(modifier = Modifier.height(32.dp))
    }
}

/**
 * Remind Me (Android ErrandBrainSettingsScreen). Timed reminders always go to Remind Me here (no calendar or Clock app);
 * [formatTime] writes a reminder's time like the platform's short time format.
 */
@Composable
fun RemindMeSettingsScreen(
    viewModel: ErrandBrainSettingsViewModel,
    list: RemindMeList,
    formatTime: (Long) -> String,
    onBack: () -> Unit,
) {
    val state = viewModel.state
    var version by remember { mutableIntStateOf(0) }
    PluginSettingsScaffold(
        title = stringResource(Res.string.compose_plugin_settings_title, stringResource(Res.string.plugin_remind_me_name)),
        onBack = onBack,
    ) {
        PluginSettingsSectionTitle(stringResource(Res.string.compose_general))
        PluginSettingsCard {
            PluginSwitchRow(stringResource(Res.string.compose_errand_enabled), state.enabled, viewModel::onEnabledChange)
            Spacer(modifier = Modifier.height(8.dp))
            PluginNote(stringResource(Res.string.plugin_ios_remind_me_help))
        }

        PluginSettingsSectionTitle(stringResource(Res.string.plugin_remind_me_list_title))
        RemindMeListCard(list, formatTime, version) { version++ }

        PluginSettingsSectionTitle(stringResource(Res.string.compose_reminders))
        PluginSettingsCard {
            PluginSwitchRow(stringResource(Res.string.compose_reminders_enabled), state.reminderEnabled, viewModel::onReminderEnabledChange)
            if (state.reminderEnabled) {
                Spacer(modifier = Modifier.height(12.dp))
                PluginFieldLabel(stringResource(Res.string.plugin_remind_me_save_to))
                Spacer(modifier = Modifier.height(8.dp))
                PluginFilterChip(selected = true, onClick = {}, label = stringResource(Res.string.plugin_remind_me_target_app))
            }
        }

        PluginSettingsSectionTitle(stringResource(Res.string.compose_defaults))
        PluginSettingsCard {
            PluginFieldLabel(stringResource(Res.string.compose_default_priority))
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                priorityOptions.forEach { priority ->
                    PluginFilterChip(
                        selected = state.defaultPriority == priority,
                        onClick = { viewModel.onDefaultPrioritySelected(priority) },
                        label = priority.replaceFirstChar { it.titlecase() },
                    )
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
            PluginFieldLabel(stringResource(Res.string.compose_default_category))
            Spacer(modifier = Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                categoryOptions.forEach { category ->
                    PluginFilterChip(
                        selected = state.defaultCategory == category,
                        onClick = { viewModel.onDefaultCategorySelected(category) },
                        label = category.replaceFirstChar { it.titlecase() },
                    )
                }
            }
        }

        PluginSettingsSectionTitle(stringResource(Res.string.compose_task_history))
        PluginHistoryCard(
            maxHistoryLabel = stringResource(Res.string.compose_max_stored_tasks, state.maxHistory),
            maxHistory = state.maxHistory,
            valueRange = 50f..1000f,
            steps = 94,
            onMaxHistoryChange = viewModel::onMaxHistoryChange,
            onClearHistory = {
                viewModel.onClearHistory()
                version++
            },
        )
        Spacer(modifier = Modifier.height(32.dp))
    }
}

/** The list: upcoming reminders, then open tasks, then done ones (tap to check off, bin to delete). */
@Composable
private fun RemindMeListCard(list: RemindMeList, formatTime: (Long) -> String, version: Int, onChanged: () -> Unit) {
    val reminders = remember(version) { list.reminders().filter { !it.isTriggered }.sortedBy { it.reminderTime } }
    val tasks = remember(version) {
        list.tasks().sortedWith(compareBy<com.fersaiyan.cyanbridge.shared.plugins.RemindMeTask> { it.isCompleted }.thenByDescending { it.timestampMs })
    }
    val deleteLabel = stringResource(Res.string.plugin_remind_me_delete)
    PluginSettingsCard {
        if (reminders.isEmpty() && tasks.isEmpty()) {
            Text(
                stringResource(Res.string.plugin_remind_me_list_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        reminders.forEach { reminder ->
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(Res.string.plugin_remind_me_list_reminder, formatTime(reminder.reminderTime), reminder.title),
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                )
                IconButton(onClick = { list.deleteReminder(reminder.id); onChanged() }) {
                    Icon(Icons.Filled.Delete, contentDescription = deleteLabel)
                }
            }
        }
        tasks.forEach { task ->
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = task.isCompleted, onCheckedChange = { list.setTaskCompleted(task.id, it); onChanged() })
                Text(
                    task.title,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                    textDecoration = if (task.isCompleted) TextDecoration.LineThrough else null,
                    color = if (task.isCompleted) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                )
                IconButton(onClick = { list.deleteTask(task.id); onChanged() }) {
                    Icon(Icons.Filled.Delete, contentDescription = deleteLabel)
                }
            }
        }
    }
}

/**
 * Walking Aid on iPhone (Android WalkingAidSettingsScreen) with what it has there: no depth, ride help, image history,
 * benchmarks or choice of models.
 */
@Composable
fun WalkingAidSettingsScreen(
    vm: WalkingAidSettingsViewModel,
    onBack: () -> Unit,
    onKeepRunningChange: (Boolean) -> Unit,
    onShortcutChanged: () -> Unit = {},
    ride: com.fersaiyan.cyanbridge.shared.platform.RideInput? = null,
) {
    LaunchedEffect(vm) { vm.followService() }
    val hasCamera = vm.hasCamera
    PluginSettingsScaffold(title = stringResource(Res.string.walking_aid_settings), onBack = onBack) {
        if (!hasCamera) {
            PluginSettingsCard {
                Text(
                    stringResource(Res.string.compose_camera_hardware_required),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.error,
                )
                Spacer(modifier = Modifier.height(4.dp))
                PluginNote(stringResource(Res.string.compose_walking_camera_description, vm.cameraUnavailableReason.orEmpty()))
            }
        }

        PluginSettingsSectionTitle(stringResource(Res.string.walking_aid_general))
        // Walking Aid is started from the glasses shortcut or by voice and shows itself on the glasses shortcut while
        // it runs, so this screen has no on/off switch.
        PluginSettingsCard {
            PluginNote(stringResource(Res.string.walk_iphone_limits))
            Spacer(modifier = Modifier.height(12.dp))
            PluginFieldLabel(stringResource(Res.string.walk_model_title))
            PluginNote(
                stringResource(
                    when {
                        vm.detectorReady -> Res.string.walk_model_ready
                        vm.installingModel -> Res.string.walk_model_downloading
                        vm.modelDownload is WalkingAidModelDownload.Failed -> Res.string.walk_download_failed
                        else -> Res.string.walk_model_missing
                    },
                ),
            )
            if (!vm.detectorReady && !vm.installingModel) {
                Spacer(modifier = Modifier.height(8.dp))
                Button(onClick = { vm.onDownloadModel(NativePluginIds.WALKING_AID, "") }, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(Res.string.walk_model_download))
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
            KeepRunningRow(NativePluginIds.WALKING_AID, onKeepRunningChange)
            Spacer(modifier = Modifier.height(12.dp))
            PluginFieldLabel(stringResource(Res.string.walk_mode_title))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PluginFilterChip(vm.aidMode == WalkingAidMode.WALKING, { vm.onAidModeSelected(WalkingAidMode.WALKING) }, stringResource(Res.string.walk_mode_walking))
                PluginFilterChip(vm.aidMode == WalkingAidMode.EXPLORE, { vm.onAidModeSelected(WalkingAidMode.EXPLORE) }, stringResource(Res.string.walk_mode_explore))
            }
            PluginNote(stringResource(if (vm.aidMode == WalkingAidMode.WALKING) Res.string.walk_mode_walking_help else Res.string.walk_mode_explore_help))
            vm.liveVideoMode?.let { video ->
                Spacer(modifier = Modifier.height(12.dp))
                PluginFieldLabel(stringResource(Res.string.walk_camera_title))
                val photos = vm.videoMode == WalkingAidVideoMode.PERIODIC_PHOTOS
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PluginFilterChip(!photos, { vm.onVideoModeSelected(video) }, stringResource(Res.string.walk_camera_video))
                    PluginFilterChip(photos, { vm.onVideoModeSelected(WalkingAidVideoMode.PERIODIC_PHOTOS) }, stringResource(Res.string.walk_camera_photos))
                }
                PluginNote(stringResource(if (photos) Res.string.walk_camera_photos_help else Res.string.walk_camera_video_help))
            }
            Spacer(modifier = Modifier.height(12.dp))
            PluginFieldLabel(stringResource(Res.string.walking_aid_capture_interval))
            Spacer(modifier = Modifier.height(8.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                walkingIntervalOptions.forEach { option ->
                    PluginFilterChip(
                        selected = vm.captureInterval == option,
                        onClick = { vm.onCaptureIntervalSelected(option) },
                        label = stringResource(Res.string.compose_walking_seconds, option),
                    )
                }
            }
        }

        PluginSettingsSectionTitle(stringResource(Res.string.compose_glasses_tab))
        NativePluginShortcutPreference(NativePluginIds.WALKING_AID, stringResource(Res.string.walking_aid_title), onShortcutChanged)

        PluginSettingsSectionTitle(stringResource(Res.string.walking_aid_output))
        PluginSettingsCard {
            PluginSwitchRow(stringResource(Res.string.walking_aid_tts_enabled), vm.ttsEnabled, vm::onTtsEnabledChange)
            Spacer(modifier = Modifier.height(8.dp))
            val speechRateLabel = stringResource(Res.string.walking_aid_speech_rate)
            val speechRateValue = stringResource(Res.string.walking_aid_speech_rate_value, oneDecimal(vm.speechRate))
            Text(speechRateLabel)
            Text(speechRateValue)
            Slider(
                modifier = Modifier.semantics {
                    contentDescription = speechRateLabel
                    stateDescription = speechRateValue
                },
                value = vm.speechRate,
                onValueChange = vm::onSpeechRateChange,
                valueRange = 0.5f..2f,
                steps = 14,
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(stringResource(Res.string.walking_aid_directions))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PluginFilterChip(!vm.clockDirections, { vm.onClockDirectionsChange(false) }, stringResource(Res.string.walking_aid_directions_sides))
                PluginFilterChip(vm.clockDirections, { vm.onClockDirectionsChange(true) }, stringResource(Res.string.walking_aid_directions_clock))
            }
            PluginSwitchRow(stringResource(Res.string.walking_aid_phone_vibration), vm.phoneVibration, vm::onPhoneVibrationChange)
            PluginSwitchRow(stringResource(Res.string.walking_aid_safety_disclaimer), vm.safetyDisclaimerEnabled, vm::onSafetyDisclaimerChange)
            PluginSwitchRow(stringResource(Res.string.walk_sign_reader), vm.signReaderEnabled, vm::onSignReaderChange)
            PluginSwitchRow(stringResource(Res.string.walk_fast_narration), vm.fastNarration, vm::onFastNarrationChange)
            PluginNote(stringResource(Res.string.walk_fast_narration_description))
        }

        ride?.let { RideCarSection(it, readerOn = vm.signReaderEnabled) }

        Spacer(modifier = Modifier.height(32.dp))
    }
}

/** "1.5" for the speech-rate label (Android formats it with %.1f). */
internal fun oneDecimal(value: Float): String {
    val tenths = kotlin.math.round(value * 10f).toInt()
    return "${tenths / 10}.${kotlin.math.abs(tenths % 10)}"
}
