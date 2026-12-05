package com.fersaiyan.cyanbridge.shared.plugins.settings

import com.fersaiyan.cyanbridge.shared.platform.PlatformPreferences
import com.fersaiyan.cyanbridge.shared.plugins.NativePluginIds
import com.fersaiyan.cyanbridge.shared.prefs.PluginPrefs.MeetingSparkNotes
import com.fersaiyan.cyanbridge.shared.prefs.get

data class MeetingSparkNotesSettingsState(
    val enabled: Boolean,
    /** Transcribe and summarize every recording when it stops (else only on request). */
    val autoProcess: Boolean,
    val labelSpeakers: Boolean,
    val includeTimestamps: Boolean,
    val summaryStyle: String,
    val includeParticipants: Boolean,
    val includeActionItems: Boolean,
    val customPrompt: String,
)

class MeetingSparkNotesSettingsViewModel(
    store: PlatformPreferences,
    catalog: PlatformPreferences,
    host: NativePluginHost,
    private val summarizeCurrentMeeting: () -> Unit,
    /** Which transcriber this phone uses for meetings (for example "Parakeet on this phone (NPU)"). */
    val transcriberLabel: () -> String = { "" },
) : NativePluginSettingsViewModel<MeetingSparkNotesSettingsState>(
    NativePluginIds.MEETING_SPARK_NOTES, store, catalog, host,
    {
        MeetingSparkNotesSettingsState(
            enabled = this[MeetingSparkNotes.enabled],
            autoProcess = this[MeetingSparkNotes.autoProcess],
            labelSpeakers = this[MeetingSparkNotes.labelSpeakers],
            includeTimestamps = this[MeetingSparkNotes.includeTimestamps],
            summaryStyle = this[MeetingSparkNotes.summaryStyle],
            includeParticipants = this[MeetingSparkNotes.includeParticipants],
            includeActionItems = this[MeetingSparkNotes.includeActionItems],
            customPrompt = this[MeetingSparkNotes.customPrompt],
        )
    },
) {
    fun onEnabledChange(enabled: Boolean) = switchPlugin(MeetingSparkNotes.enabled, enabled) { copy(enabled = it) }
    fun onSummaryStyleSelected(style: String) = save(MeetingSparkNotes.summaryStyle, style) { copy(summaryStyle = it) }
    fun onIncludeParticipantsChange(include: Boolean) =
        save(MeetingSparkNotes.includeParticipants, include) { copy(includeParticipants = it) }
    fun onIncludeActionItemsChange(include: Boolean) =
        save(MeetingSparkNotes.includeActionItems, include) { copy(includeActionItems = it) }
    fun onCustomPromptChange(prompt: String) =
        savePrompt(MeetingSparkNotes.customPrompt, prompt, MAX_CUSTOM_PROMPT_LENGTH) { copy(customPrompt = it) }
    fun onAutoProcessChange(auto: Boolean) = save(MeetingSparkNotes.autoProcess, auto) { copy(autoProcess = it) }
    fun onLabelSpeakersChange(label: Boolean) = save(MeetingSparkNotes.labelSpeakers, label) { copy(labelSpeakers = it) }
    fun onTimestampsChange(include: Boolean) = save(MeetingSparkNotes.includeTimestamps, include) { copy(includeTimestamps = it) }
    fun onSummarizeCurrentMeeting() = summarizeCurrentMeeting()

    companion object {
        const val MAX_CUSTOM_PROMPT_LENGTH = 1500
    }
}
