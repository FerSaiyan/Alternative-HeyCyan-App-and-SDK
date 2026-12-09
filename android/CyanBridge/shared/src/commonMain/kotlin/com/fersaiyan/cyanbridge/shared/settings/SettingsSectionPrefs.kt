package com.fersaiyan.cyanbridge.shared.settings

import com.fersaiyan.cyanbridge.shared.platform.PlatformPreferences
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs

/**
 * Which Settings sections are open, kept between visits: the same file and keys as Android's
 * SettingsDestination ("settings_sections", `section_expanded_<legacy card name>`), and the same default —
 * every section open except Accessibility, which most users never need.
 */
object SettingsSectionPrefs {
    fun key(section: SettingsSection): String {
        val legacyCardName = when (section) {
            SettingsSection.AI_AUTOMATION -> "card_agent_provider"
            SettingsSection.MEMORY_PRIVACY -> "card_memory_privacy"
            SettingsSection.TRANSCRIPTS -> "card_transcripts"
            SettingsSection.DATA -> "card_data"
            SettingsSection.ACCESSIBILITY -> "card_accessibility"
            SettingsSection.FAQ -> "card_faq"
            SettingsSection.SUPPORT -> "support"
        }
        return "section_expanded_$legacyCardName"
    }

    fun defaultExpanded(section: SettingsSection): Boolean = section != SettingsSection.ACCESSIBILITY

    fun load(store: PlatformPreferences = AppPrefs.SettingsSections.store()): Set<SettingsSection> =
        SettingsSection.entries.filterTo(mutableSetOf()) { section ->
            val pref = AppPrefs.SettingsSections.expanded[key(section)]
            if (pref.isSet(store)) pref.read(store) else defaultExpanded(section)
        }

    /** Opens or closes [section] and remembers it; returns the new set. */
    fun toggle(
        expanded: Set<SettingsSection>,
        section: SettingsSection,
        store: PlatformPreferences = AppPrefs.SettingsSections.store(),
    ): Set<SettingsSection> {
        val next = if (section in expanded) expanded - section else expanded + section
        AppPrefs.SettingsSections.expanded[key(section)].write(store, section in next)
        return next
    }
}
