package com.fersaiyan.cyanbridge.ai.live

import android.content.Context
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs.GeminiLive
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs.GeminiLiveSecrets
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set

/**
 * Optional "bring your own key" route for Gemini Live. When enabled with a non-blank key, the
 * app connects straight to Google's Live API and bills the user's own Google account: no
 * CyanBridge sign-in, relay quota or 10-image free-tier cap applies.
 *
 * The key lives in the secure (Keystore-backed) [GeminiLiveSecrets] file, which is excluded from
 * cloud backup and device transfer, and it is never logged or put in a URL.
 */
object GeminiLiveOwnKeyPrefs {
    /** Current Live model per https://aistudio.google.com/docs/live-api/get-started-websocket. */
    const val DEFAULT_MODEL = "models/gemini-3.8-live"

    /** Speech-to-speech interpreter model: audio in, translated audio out, no tools or images. */
    const val TRANSLATE_MODEL = "models/gemini-3.5-live-translate-preview"

    /** A selectable Live model. [translation] models take audio only and need a target language. */
    data class LiveModel(val id: String, val label: String, val translation: Boolean = false)

    /** Live API models from the Gemini model list (aistudio.google.com/docs/models), newest first. */
    val MODELS: List<LiveModel> = listOf(
        LiveModel(DEFAULT_MODEL, "Gemini 3.8 Live (default, fastest)"),
        LiveModel("models/gemini-3.8-live-extended-thinking", "Gemini 3.8 Live Extended Thinking (more reasoning, slower)"),
        LiveModel(TRANSLATE_MODEL, "Gemini 3.5 Live Translate (interpreter, audio only)", translation = true),
        LiveModel("models/gemini-3.1-flash-live-preview", "Gemini 3.1 Flash Live (legacy preview)"),
        LiveModel("models/gemini-2.5-flash-native-audio-preview-12-2025", "Gemini 2.5 Flash Live (legacy, limited access)"),
    )

    /** BCP-47 targets supported by Live Translate (aistudio.google.com/docs/live-api/live-translate). */
    val TRANSLATE_LANGUAGES: List<Pair<String, String>> = listOf(
        "af" to "Afrikaans", "ak" to "Akan", "sq" to "Albanian", "am" to "Amharic", "ar" to "Arabic",
        "hy" to "Armenian", "az" to "Azerbaijani", "eu" to "Basque", "be" to "Belarusian", "bn" to "Bengali",
        "bg" to "Bulgarian", "my" to "Burmese (Myanmar)", "ca" to "Catalan", "zh-Hans" to "Chinese (Simplified)",
        "zh-Hant" to "Chinese (Traditional)", "hr" to "Croatian", "cs" to "Czech", "da" to "Danish", "nl" to "Dutch",
        "en" to "English", "et" to "Estonian", "fil" to "Filipino", "fi" to "Finnish", "fr" to "French",
        "gl" to "Galician", "ka" to "Georgian", "de" to "German", "el" to "Greek", "gu" to "Gujarati", "ha" to "Hausa",
        "he" to "Hebrew", "hi" to "Hindi", "hu" to "Hungarian", "is" to "Icelandic", "id" to "Indonesian",
        "it" to "Italian", "ja" to "Japanese", "jv" to "Javanese", "kn" to "Kannada", "kk" to "Kazakh", "km" to "Khmer",
        "rw" to "Kinyarwanda", "ko" to "Korean", "lo" to "Lao", "lv" to "Latvian", "lt" to "Lithuanian",
        "mk" to "Macedonian", "ms" to "Malay", "ml" to "Malayalam", "mr" to "Marathi", "mn" to "Mongolian",
        "ne" to "Nepali", "nb" to "Norwegian", "fa" to "Persian", "pl" to "Polish", "pt-BR" to "Portuguese (Brazil)",
        "pt-PT" to "Portuguese (Portugal)", "pa" to "Punjabi", "ro" to "Romanian", "ru" to "Russian", "sr" to "Serbian",
        "sd" to "Sindhi", "si" to "Sinhala", "sk" to "Slovak", "sl" to "Slovenian", "es" to "Spanish",
        "su" to "Sundanese", "sw" to "Swahili", "sv" to "Swedish", "ta" to "Tamil", "te" to "Telugu", "th" to "Thai",
        "tr" to "Turkish", "uk" to "Ukrainian", "ur" to "Urdu", "uz" to "Uzbek", "vi" to "Vietnamese", "zu" to "Zulu",
    )

    const val DEFAULT_TRANSLATE_TARGET = "en"

    fun apiKey(context: Context): String = GeminiLiveSecrets.apiKey[context].trim()

    fun isEnabled(context: Context): Boolean = GeminiLive.useOwnApiKey[context]

    /** True only when the toggle is on and a key is stored: the route the next session will use. */
    fun isActive(context: Context): Boolean = isEnabled(context) && apiKey(context).isNotBlank()

    fun model(context: Context): String = normalizeModel(GeminiLive.ownKeyModel[context])

    fun setModel(context: Context, model: String) {
        GeminiLive.ownKeyModel[context] = normalizeModel(model)
    }

    fun isTranslationModel(model: String): Boolean =
        MODELS.firstOrNull { it.id == normalizeModel(model) }?.translation == true

    /** The own-key route is on and set to the interpreter model: Live takes audio only. */
    fun isTranslationActive(context: Context): Boolean = isActive(context) && isTranslationModel(model(context))

    fun translateTarget(context: Context): String =
        GeminiLive.ownKeyTranslateTarget[context].takeIf { code -> TRANSLATE_LANGUAGES.any { it.first == code } }
            ?: DEFAULT_TRANSLATE_TARGET

    fun setTranslateTarget(context: Context, code: String) {
        GeminiLive.ownKeyTranslateTarget[context] =
            code.takeIf { c -> TRANSLATE_LANGUAGES.any { it.first == c } } ?: DEFAULT_TRANSLATE_TARGET
    }

    fun modelLabel(model: String): String =
        MODELS.firstOrNull { it.id == normalizeModel(model) }?.label ?: normalizeModel(model).removePrefix("models/")

    fun languageLabel(code: String): String = TRANSLATE_LANGUAGES.firstOrNull { it.first == code }?.second ?: code

    /**
     * Saves the key and toggles the route. A blank key clears the stored key and turns the route
     * off, so the relay is used again.
     */
    fun save(context: Context, apiKey: String, model: String? = null) {
        val key = apiKey.trim()
        GeminiLiveSecrets.apiKey[context] = key
        // Null keeps the stored model choice; blank resets it to [DEFAULT_MODEL].
        model?.let { GeminiLive.ownKeyModel[context] = it.trim() }
        GeminiLive.useOwnApiKey[context] = key.isNotBlank()
    }

    fun clear(context: Context) = save(context, "")

    /** Accepts "gemini-…" or "models/gemini-…"; blank means [DEFAULT_MODEL]. */
    fun normalizeModel(raw: String): String {
        val model = raw.trim()
        if (model.isBlank()) return DEFAULT_MODEL
        return if (model.startsWith("models/")) model else "models/$model"
    }

    /** Shows only the last four characters, e.g. "••••abcd", for status lines. */
    fun maskedKey(context: Context): String {
        val key = apiKey(context)
        return if (key.length <= 4) "••••" else "••••" + key.takeLast(4)
    }
}
