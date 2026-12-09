package com.fersaiyan.cyanbridge.shared.platform

import platform.Foundation.NSLocale
import platform.Foundation.preferredLanguages

/**
 * The app language (Android: ImageQuestionPreferences.appLanguageTag): the in-app choice ([IosAppLanguage], also
 * written to AppleLanguages, which this process may only read back at its next launch), else the iPhone's first
 * preferred language. Spoken cues, answers' voice and the speech recognizer all follow it.
 */
actual fun platformLanguageTag(): String =
    IosAppLanguage.selectedTag ?: (NSLocale.preferredLanguages.firstOrNull() as? String) ?: "en"
