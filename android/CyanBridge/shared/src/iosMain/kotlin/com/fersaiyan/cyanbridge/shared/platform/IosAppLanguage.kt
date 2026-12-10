package com.fersaiyan.cyanbridge.shared.platform

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs
import com.fersaiyan.cyanbridge.shared.ui.onboarding.OnboardingLanguageOption
import platform.Foundation.NSUserDefaults

/**
 * In-app language choice (Android: AppLanguage + AppLanguagePreferences).
 * Compose resources read the locale from NSLocale.preferredLanguages, which
 * follows the "AppleLanguages" default, so the host re-keys its content on
 * [selectedId] to reload every string without restarting the app.
 */
object IosAppLanguage {
    private class Language(val id: String, val tag: String, val label: String)

    private val languages = listOf(
        Language("SYSTEM", "", com.fersaiyan.cyanbridge.shared.ui.SYSTEM_DEFAULT_LANGUAGE_LABEL),
        Language("ENGLISH", "en", "English"),
        Language("PORTUGUESE_BRAZIL", "pt-BR", "Português (Brasil)"),
        Language("SPANISH", "es", "Español"),
        Language("GERMAN", "de", "Deutsch"),
        Language("FRENCH", "fr", "Français"),
        Language("ITALIAN", "it", "Italiano"),
        Language("CHINESE_SIMPLIFIED", "zh-CN", "中文（简体）"),
        Language("KOREAN", "ko", "한국어"),
        Language("RUSSIAN", "ru", "Русский"),
    )

    private const val APPLE_LANGUAGES = "AppleLanguages"

    var selectedId: String by mutableStateOf(
        AssistantPrefs.Language.selected.get()?.takeIf { id -> languages.any { it.id == id } } ?: "SYSTEM",
    )
        private set

    val options: List<OnboardingLanguageOption>
        get() = languages.map { OnboardingLanguageOption(id = it.id, label = it.label) }

    val selectedLabel: String
        get() = languages.first { it.id == selectedId }.label

    /** The language chosen in the app ("pt-BR"), or null when it follows the iPhone's ("System default"). */
    val selectedTag: String?
        get() = languages.firstOrNull { it.id == selectedId }?.tag?.ifEmpty { null }

    fun select(id: String) {
        val language = languages.firstOrNull { it.id == id } ?: return
        AssistantPrefs.Language.selected.set(language.id)
        val defaults = NSUserDefaults.standardUserDefaults
        if (language.tag.isEmpty()) {
            defaults.removeObjectForKey(APPLE_LANGUAGES)
        } else {
            defaults.setObject(listOf(language.tag), APPLE_LANGUAGES)
        }
        selectedId = language.id
    }
}
