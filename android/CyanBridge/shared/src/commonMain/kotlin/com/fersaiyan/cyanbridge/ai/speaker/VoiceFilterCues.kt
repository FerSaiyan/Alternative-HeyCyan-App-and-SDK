package com.fersaiyan.cyanbridge.ai.speaker

/** Spoken feedback of "Answer only my voice" (Android: ImageQuestionDefaults.notWearerCueForLanguage). */
object VoiceFilterCues {
    /** Spoken instead of an answer when "Answer only my voice" heard someone else. */
    fun notWearer(languageTag: String): String = when (languageTag.substringBefore('-').substringBefore('_').lowercase()) {
        "pt" -> "Não é a sua voz."
        "es" -> "No es tu voz."
        "de" -> "Nicht deine Stimme."
        "fr" -> "Ce n'est pas votre voix."
        "it" -> "Non è la tua voce."
        "zh" -> "不是你的声音。"
        "ko" -> "사용자 목소리가 아니에요."
        "ru" -> "Это не ваш голос."
        else -> "Not your voice."
    }
}
