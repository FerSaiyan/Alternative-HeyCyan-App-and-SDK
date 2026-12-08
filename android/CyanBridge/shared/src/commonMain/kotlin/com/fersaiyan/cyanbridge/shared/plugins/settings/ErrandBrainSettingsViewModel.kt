package com.fersaiyan.cyanbridge.shared.plugins.settings

import com.fersaiyan.cyanbridge.shared.platform.PlatformPreferences
import com.fersaiyan.cyanbridge.shared.plugins.NativePluginIds
import com.fersaiyan.cyanbridge.shared.prefs.PluginPrefs.ErrandBrain
import com.fersaiyan.cyanbridge.shared.prefs.get

/** Remind Me's settings (the listening and cloud task-parsing options are gone; their preferences are left as they were). */
data class ErrandBrainSettingsState(
    val enabled: Boolean,
    val reminderEnabled: Boolean,
    val defaultPriority: String,
    val defaultCategory: String,
    val maxHistory: Int,
)

class ErrandBrainSettingsViewModel(
    store: PlatformPreferences,
    catalog: PlatformPreferences,
    host: NativePluginHost,
) : NativePluginSettingsViewModel<ErrandBrainSettingsState>(
    NativePluginIds.ERRAND_BRAIN, store, catalog, host,
    {
        ErrandBrainSettingsState(
            enabled = this[ErrandBrain.enabled],
            reminderEnabled = this[ErrandBrain.reminderEnabled],
            defaultPriority = this[ErrandBrain.defaultPriority],
            defaultCategory = this[ErrandBrain.defaultCategory],
            maxHistory = this[ErrandBrain.maxHistory],
        )
    },
) {
    fun onEnabledChange(enabled: Boolean) = switchPlugin(ErrandBrain.enabled, enabled) { copy(enabled = it) }
    fun onReminderEnabledChange(enabled: Boolean) =
        save(ErrandBrain.reminderEnabled, enabled) { copy(reminderEnabled = it) }
    fun onDefaultPrioritySelected(priority: String) =
        save(ErrandBrain.defaultPriority, priority) { copy(defaultPriority = it) }
    fun onDefaultCategorySelected(category: String) =
        save(ErrandBrain.defaultCategory, category) { copy(defaultCategory = it) }
    fun onMaxHistoryChange(maxHistory: Int) = save(ErrandBrain.maxHistory, maxHistory) { copy(maxHistory = it) }
}
