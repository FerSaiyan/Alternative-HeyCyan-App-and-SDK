package com.fersaiyan.cyanbridge.shared.plugins

import com.fersaiyan.cyanbridge.shared.platform.PlatformPreferences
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
