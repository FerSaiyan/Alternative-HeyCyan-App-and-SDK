package com.fersaiyan.cyanbridge.shared.assistant

import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set

/**
 * The follow-up window: after an answer the app listens again for [LISTEN_MS] (one beep), so the next question needs
 * no "Hey Cyan". One setting for both apps (AssistantPrefs.QuestionRouting.followUps, on by default as Android always
 * did): Android's SpokenQuestionFlow and the iOS transcript path (GlassesAssistant) read it; Settings and the voice
 * commands "ligar continuação" / "desligar continuação" change it.
 */
object SpokenFollowUps {
    /** Android's follow-up window (SpokenQuestionSettings.followUpWindowMs). */
    const val LISTEN_MS = 4_000L

    /** After this many follow-ups in a row the app stops listening by itself, so no sound can keep a conversation going. */
    const val MAX_IN_A_ROW = 10

    /** Voiced sound a follow-up needs without a break: more than a question's, because nobody may be speaking. */
    const val MINIMUM_SPEECH_MS = 160L

    fun enabled(): Boolean = AssistantPrefs.QuestionRouting.store()[AssistantPrefs.QuestionRouting.followUps]

    fun setEnabled(on: Boolean) {
        AssistantPrefs.QuestionRouting.store()[AssistantPrefs.QuestionRouting.followUps] = on
    }

    private val ON = Regex("""^(?:(?:ligar|ligue|liga|ativar|ative|ativa|activar|activa|turn on|enable|start)(?: a| la| the)? (?:continuacao|continuacion|follow ?ups?|conversation mode|modo continuo))$""")
    private val OFF = Regex("""^(?:(?:desligar|desligue|desliga|desativar|desative|desativa|desactivar|desactiva|turn off|disable|stop)(?: a| la| the)? (?:continuacao|continuacion|follow ?ups?|conversation mode|modo continuo))$""")

    /** "ligar continuação" → true, "desligar continuação" → false (any case and accents); anything else → null. */
    fun parseToggle(transcript: String): Boolean? {
        val text = SpokenText.plain(transcript)
        return when {
            ON.matches(text) -> true
            OFF.matches(text) -> false
            else -> null
        }
    }

    /** What the glasses say after the switch, in the app language (pt, es; English otherwise). */
    fun confirmation(on: Boolean, languageTag: String): String = when (languageTag.substringBefore('-').substringBefore('_').lowercase()) {
        "pt" -> if (on) "Continuação ligada. Depois de cada resposta, fale após o bipe sem dizer Hey Cyan." else "Continuação desligada."
        "es" -> if (on) "Continuación activada. Después de cada respuesta, habla tras el pitido sin decir Hey Cyan." else "Continuación desactivada."
        else -> if (on) "Follow-ups on. After each answer, speak after the beep without saying Hey Cyan." else "Follow-ups off."
    }
}
