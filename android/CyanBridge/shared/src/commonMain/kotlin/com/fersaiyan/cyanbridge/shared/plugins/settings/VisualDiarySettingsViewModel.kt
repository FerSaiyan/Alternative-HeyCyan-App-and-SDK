package com.fersaiyan.cyanbridge.shared.plugins.settings

import com.fersaiyan.cyanbridge.shared.platform.PlatformPreferences
import com.fersaiyan.cyanbridge.shared.plugins.NativePluginIds
import com.fersaiyan.cyanbridge.shared.prefs.PluginPrefs.VisualDiary
import com.fersaiyan.cyanbridge.shared.prefs.get

data class VisualDiarySettingsState(val enabled: Boolean, val intervalMinutes: Int, val customPrompt: String)

/** Visual Diary's settings on hosts that keep its schedule themselves (iPhone). */
class VisualDiarySettingsViewModel(
    store: PlatformPreferences,
    catalog: PlatformPreferences,
    host: NativePluginHost,
) : NativePluginSettingsViewModel<VisualDiarySettingsState>(
    NativePluginIds.VISUAL_DIARY, store, catalog, host,
    {
        VisualDiarySettingsState(
            enabled = this[VisualDiary.enabled],
            intervalMinutes = this[VisualDiary.intervalMinutes],
            customPrompt = this[VisualDiary.customPrompt],
        )
    },
) {
    fun onEnabledChange(enabled: Boolean) = switchPlugin(VisualDiary.enabled, enabled) { copy(enabled = it) }
    fun onIntervalSelected(minutes: Int) = save(VisualDiary.intervalMinutes, minutes) { copy(intervalMinutes = it) }
    fun onCustomPromptChange(prompt: String) = savePrompt(VisualDiary.customPrompt, prompt, MAX_PROMPT_LENGTH) { copy(customPrompt = it) }

    companion object {
        const val MAX_PROMPT_LENGTH = 1_500
        val INTERVALS = listOf(5, 10, 15, 30, 60)
    }
}
