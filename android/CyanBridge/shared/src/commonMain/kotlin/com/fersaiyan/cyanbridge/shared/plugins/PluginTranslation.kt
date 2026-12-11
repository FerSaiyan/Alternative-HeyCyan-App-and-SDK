package com.fersaiyan.cyanbridge.shared.plugins

import com.fersaiyan.cyanbridge.shared.platform.PlatformPreferences
import com.fersaiyan.cyanbridge.shared.platform.platformLanguageTag
import com.fersaiyan.cyanbridge.shared.prefs.PrefValue
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/*
 * The model prompts and saved history of Live Caption Relay and Hands-Free Translator outside the Android app module
 * (Android: LiveCaptionRelayService.translateCaption, HandsFreeTranslatorService.generateTranslation, the plugin stores).
 */

/**
 * The languages Live Caption Relay and Hands-Free Translator offer: Parakeet-TDT v3's 25 European languages (the
 * on-phone transcription), most-used first, each shown by its own name.
 */
object PluginLanguages {
    val OPTIONS = listOf(
        "en", "pt", "es", "fr", "de", "it", "nl", "pl", "ru", "uk", "sv", "da", "fi", "cs", "sk", "sl", "hr", "bg",
        "ro", "hu", "el", "et", "lv", "lt", "mt",
    )

    private val NAMES = mapOf(
        "en" to "English", "pt" to "Português", "es" to "Español", "fr" to "Français", "de" to "Deutsch",
        "it" to "Italiano", "nl" to "Nederlands", "pl" to "Polski", "ru" to "Русский", "uk" to "Українська",
        "sv" to "Svenska", "da" to "Dansk", "fi" to "Suomi", "cs" to "Čeština", "sk" to "Slovenčina",
        "sl" to "Slovenščina", "hr" to "Hrvatski", "bg" to "Български", "ro" to "Română", "hu" to "Magyar",
        "el" to "Ελληνικά", "et" to "Eesti", "lv" to "Latviešu", "lt" to "Lietuvių", "mt" to "Malti",
        "zh" to "中文", "ja" to "日本語", "ko" to "한국어",
    )

    /** The app's own languages that Parakeet also hears: the chips shown first. */
    val MAIN = listOf("en", "pt", "es", "fr", "de", "it", "ru")

    /** The rest, under "Other languages". */
    val OTHERS = OPTIONS - MAIN.toSet()

    fun name(language: String): String = NAMES[language] ?: language.uppercase()

    /** The chip label: the language code ("PT"); screen readers get [name]. */
    fun short(language: String): String = language.uppercase()

    /** [MAIN], plus a saved choice outside every list (an older build's zh/ja/ko) so it stays visible. */
    fun mainChoices(selected: String): List<String> =
        if (selected.isBlank() || selected in OPTIONS) MAIN else MAIN + selected

    /**
     * "Your language" (the translator's and the captions' target): the saved choice, else the app's language — the
     * wearer hears other people translated into the language they use the app in.
     */
    fun yours(saved: String, appLanguageTag: String = platformLanguageTag()): String =
        saved.ifBlank { appLanguageTag.substringBefore('-').substringBefore('_').lowercase().ifBlank { "en" } }
}

object PluginTranslation {
    /** The speech locale of one of the translator's language codes (Android TranslatorTwoWay.locale). */
    fun localeTag(language: String): String = when (language) {
        "en" -> "en-US"
        "es" -> "es-ES"
        "fr" -> "fr-FR"
        "de" -> "de-DE"
        "it" -> "it-IT"
        "pt" -> "pt-BR"
        "zh" -> "zh-CN"
        "ja" -> "ja-JP"
        "ko" -> "ko-KR"
        else -> language.ifBlank { "en-US" }
    }

    /** Hands-Free Translator's request for one phrase. */
    fun translationPrompt(phrase: String, sourceLanguage: String, targetLanguage: String, autoDetect: Boolean, customPrompt: String): String =
        buildString {
            append("Translate the following speech. ")
            if (autoDetect) append("Auto-detect its source language. ") else append("Source language: $sourceLanguage. ")
            append("Target language: $targetLanguage. ")
            append("Return only the translation. Speech: \"$phrase\". ")
            if (customPrompt.isNotBlank()) append("Additional instructions: $customPrompt")
        }

    /** Live Caption Relay's request for one caption. */
    fun captionPrompt(text: String, sourceLanguage: String, targetLanguage: String, customPrompt: String): String = buildString {
        append("Translate this live caption from $sourceLanguage to $targetLanguage. ")
        append("Return only the translated caption. Caption: \"$text\". ")
        if (customPrompt.isNotBlank()) append("Additional instructions: $customPrompt")
    }

    private val QUOTE_PAIRS = listOf('"' to '"', '\u201C' to '\u201D', '\u201E' to '\u201C', '\u00AB' to '\u00BB', '\u300C' to '\u300D', '\'' to '\'')

    /**
     * The model's translation as shown and spoken: without the quotes, code fence or "Translation:" label models add
     * around it (Gemini Flash-Lite quotes about half its answers); null when nothing is left.
     */
    fun cleanReply(reply: String): String? {
        var text = reply.trim().removePrefix("```").removeSuffix("```").trim()
        text = text.replace(Regex("^(translation|translated caption|tradução)\\s*:\\s*", RegexOption.IGNORE_CASE), "").trim()
        val pair = QUOTE_PAIRS.firstOrNull { (open, close) -> text.length >= 2 && text.first() == open && text.last() == close }
        if (pair != null && text.count { it == pair.first || it == pair.second } <= 2) text = text.substring(1, text.length - 1).trim()
        return text.takeIf { it.isNotBlank() }
    }

    /** The source language stored for an auto-detected phrase (Android detectLanguage). */
    fun detectLanguage(text: String): String = when {
        text.any { it in '一'..'鿿' } -> "zh"
        text.any { it in '぀'..'ゟ' || it in '゠'..'ヿ' } -> "ja"
        text.any { it in '가'..'힯' } -> "ko"
        else -> "en"
    }
}

@Serializable
data class CaptionEntry(
    val timestampMs: Long,
    val originalText: String,
    val translatedText: String? = null,
    val sourceLanguage: String,
    val targetLanguage: String? = null,
    val confidence: Float = 0f,
    val speaker: String? = null,
)

@Serializable
data class TranslationEntry(
    val timestampMs: Long,
    val originalText: String,
    val translatedText: String,
    val sourceLanguage: String,
    val targetLanguage: String,
    val confidence: Float = 1f,
    val speaker: String? = null,
)

/** A plugin's saved history: a JSON list in one preference, newest last, at most [max] entries. */
class PluginHistory<T>(private val store: PlatformPreferences, private val pref: PrefValue<String>, private val serializer: KSerializer<T>) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val list = ListSerializer(serializer)

    fun all(): List<T> = runCatching { json.decodeFromString(list, store[pref]) }.getOrDefault(emptyList())

    fun add(entry: T, max: Int) {
        store[pref] = json.encodeToString(list, (all() + entry).takeLast(max.coerceAtLeast(1)))
    }

    fun clear() {
        store[pref] = "[]"
    }
}
