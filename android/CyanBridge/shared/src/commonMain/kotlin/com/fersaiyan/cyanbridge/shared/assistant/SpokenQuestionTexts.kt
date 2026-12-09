package com.fersaiyan.cyanbridge.shared.assistant

import com.fersaiyan.cyanbridge.shared.speech.speechLanguage

/**
 * Fixed sentences of a glasses question that both apps speak, in the app language ([speechLanguage] reads the tag as
 * Android's Locale.forLanguageTag does; other languages get English).
 */
object SpokenQuestionTexts {
    /** No question was heard after the cue (SpokenQuestionFlow, Android's Classic voice question, iOS transcript path). */
    fun notHeard(languageTag: String): String = when (speechLanguage(languageTag)) {
        "pt" -> "Não ouvi nenhuma pergunta. Tente de novo."
        "es" -> "No escuché ninguna pregunta. Inténtalo de nuevo."
        "de" -> "Ich habe keine Frage gehört. Bitte versuchen Sie es noch einmal."
        "fr" -> "Je n'ai pas entendu de question. Veuillez réessayer."
        "it" -> "Non ho sentito nessuna domanda. Riprova."
        "zh" -> "我没有听到问题，请再试一次。"
        "ko" -> "질문을 듣지 못했어요. 다시 시도해 주세요."
        "ru" -> "Я не услышал вопроса. Попробуйте ещё раз."
        else -> "I couldn't hear a voice question. Please try again."
    }

    /**
     * Opens the follow-up window after an answer, after the beep, instead of the opening "Ask." (Android
     * ImageQuestionDefaults.followUpCueForLanguage, QuestionMicrophone.followUpCue).
     */
    fun followUpCue(languageTag: String): String = when (speechLanguage(languageTag)) {
        "pt" -> "Mais alguma coisa?"
        "es" -> "¿Algo más?"
        "de" -> "Sonst noch etwas?"
        "fr" -> "Autre chose ?"
        "it" -> "Altro?"
        "zh" -> "还有别的吗？"
        "ko" -> "다른 건요?"
        "ru" -> "Что-нибудь ещё?"
        else -> "Anything else?"
    }
}
