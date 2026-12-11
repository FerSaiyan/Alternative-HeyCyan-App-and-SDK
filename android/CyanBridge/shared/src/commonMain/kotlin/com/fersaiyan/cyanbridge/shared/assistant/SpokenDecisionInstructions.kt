package com.fersaiyan.cyanbridge.shared.assistant

/**
 * The texts of a spoken-question decision turn ([SpokenDecisionParser]) for platforms outside the Android app module.
 * Android keeps its own copy in the app module (ImageQuestionDefaults, RelayConversation), scored on the host with
 * tools/benchmarks/eval_spoken_route_tags.py; keep both in sync when one changes.
 */
object SpokenDecisionInstructions {
    /**
     * System instruction for a spoken question sent as bare audio (optionally after the glasses photo), with no text
     * after the recording. Instruction text after the audio made Gemma 4 E2B reply that no audio was attached (Android:
     * ImageQuestionDefaults.spokenQuestionInstruction, QuestionPromptProbeTest variant g). [languageLabel] is the app
     * language's English name ("Portuguese").
     */
    fun spokenQuestionInstruction(languageLabel: String): String =
        "You are the voice assistant in the user's smart glasses. Their message is a recording of their voice, " +
            "sometimes with a photo from the glasses camera. Reply to what they said, in the language they spoke (if " +
            "unsure, in $languageLabel). Never repeat their words. Use the photo only when they refer to something they see."

    /** "Answer only in Portuguese (pt-BR)." for text questions. */
    fun responseLanguageInstruction(languageLabel: String, languageTag: String): String =
        "Answer only in $languageLabel ($languageTag)."

    /**
     * Route tags the decision reply starts with (Android 2.6.0: ImageQuestionDefaults.SPOKEN_DECISION_ROUTES,
     * ROUTES_TIGHT_MID3, 2026-12-01 trim). Counting days goes to `[search]`: the model reads the weekday off the clock
     * line but miscounts days.
     */
    const val ROUTES =
        "Start every reply with one tag:\n" +
            "[camera] alone: it is about something they look at, hold or point to (this, these, that, here, read this, what color, how much is this, which one). You can't see without the camera; never guess.\n" +
            "[search] then a short web search query in English: it needs current information (weather, news, prices, exchange rates, scores, opening hours, schedules, traffic) or counting days to or between dates (days until a holiday, holidays left this year).\n" +
            "[live] alone: they want to start Gemini Live or live mode, just talk with you, or have you keep describing while they move. Gemini Live is always [live], never [phone].\n" +
            "[phone] then the task in one short sentence: do something on their phone (open an app, play music, call, send a message, set a timer, alarm or reminder, turn something on or off, navigate).\n" +
            "[ignore] alone: they are not talking to you: they talk to another person (by name or a pet name like honey or mom, or on a phone call: greetings, goodbyes, \"I'll be there soon\"), or they want to stop (never mind, that's all).\n" +
            "[answer] then your answer: anything else, from what they said, the local time you were given (only to read the current day, date or time) and what you know.\n" +
            "Examples (spoken in the conversation):\n" +
            "\"What color is this shirt?\" -> [camera]\n" +
            "\"What's 15 percent of 80?\" -> [answer] 12.\n" +
            "\"What day is it today?\" -> [answer] It's Friday.\n" +
            "\"Will it rain tomorrow?\" -> [search] rain forecast tomorrow\n" +
            "\"How many weeks until New Year?\" -> [search] weeks until New Year\n" +
            "\"Play some jazz on YouTube.\" -> [phone] Play jazz on YouTube.\n" +
            "\"Can you start Gemini Live?\" -> [live]\n" +
            "\"Let's just talk for a while.\" -> [live]\n" +
            "\"Sure, I'm leaving the office now, talk later.\" -> [ignore]\n" +
            "\"Pedro, pass me the salt.\" -> [ignore]\n" +
            "\"Okay, thanks, that's all.\" -> [ignore]"

    /**
     * Without phone control and with Remind Me off, nothing can set an alarm, timer or reminder: the model says so and
     * points to the plugin instead of claiming it did (Android: ImageQuestionDefaults.REMIND_ME_OFF_NOTE). Removed while
     * Remind Me is on (PluginVoiceRoutes.decisionRoutes); also the chats' note (PluginVoiceRoutes.chatNote).
     */
    const val REMIND_ME_OFF_NOTE =
        "You can't set alarms, timers or reminders: if asked, say they can turn on Remind Me in Plugins."

    private const val PHONE_ROUTE_LINE =
        "[phone] then the task in one short sentence: do something on their phone (open an app, play music, call, send a message, set a timer, alarm or reminder, turn something on or off, navigate).\n"

    /**
     * [ROUTES] without `[phone]`, for a phone the assistant cannot control (Android without the Local Agent, iOS):
     * phone requests are answered with one sentence saying so (Android: SPOKEN_DECISION_ROUTES_NO_PHONE).
     */
    val ROUTES_NO_PHONE: String = ROUTES
        .replace(PHONE_ROUTE_LINE, "")
        .replace(" Gemini Live is always [live], never [phone].", " Gemini Live is always [live].")
        .replace(
            "the local time you were given (only to read the current day, date or time) and what you know.\n",
            "the local time you were given (only to read the current day, date or time) and what you know. If they ask you " +
                "to do something on their phone " +
                "(open an app, play music, call, send a message), say in one short sentence that you can't control their " +
                "phone. $REMIND_ME_OFF_NOTE\n",
        )
        .replace(
            "\"Play some jazz on YouTube.\" -> [phone] Play jazz on YouTube.\n",
            "\"Play some jazz on YouTube.\" -> [answer] Sorry, I can't control your phone.\n",
        )
        .also { check("[phone]" !in it) }

    fun routes(phoneTasks: Boolean): String = if (phoneTasks) ROUTES else ROUTES_NO_PHONE

    /**
     * The routing note of a TRANSCRIPT question (iOS, relay or Pro): the model answers directly, or replies only `[camera]`
     * (when the glasses can take a photo: [camera]) or `[live]` (when Live can start: [live]). Same wording as [ROUTES];
     * an answer needs no tag, so a normal answer costs no extra request or time.
     */
    fun transcriptRoutes(camera: Boolean, live: Boolean): String = buildString {
        append("You are the voice assistant in the user's smart glasses. Their message is what they just said out loud, ")
        append("transcribed. Reply in the language they spoke.")
        if (camera) {
            append("\nIf answering needs to see something they are looking at, holding or pointing to (\"this\", \"these\", ")
            append("\"that\", \"here\", read this, what color, how much is this, which one, what is this, a label, an expiry ")
            append("date, a sign), reply [camera] and nothing else. You cannot see without the camera, so never guess what they see.")
        }
        if (live) {
            append("\nIf they want to start Gemini Live or live mode, a continuous conversation with you, or want you to keep ")
            append("watching and describing while they move, reply [live] and nothing else.")
        }
        append("\nOtherwise just answer, without any tag.")
    }

    /** Goes right after the photo of a photo question (Android: ImageQuestionDefaults.PHOTO_QUESTION_NOTE). */
    const val PHOTO_QUESTION_NOTE =
        "Here is the photo my glasses camera took for this question, so you can see what I'm looking at. Don't reply " +
            "[camera]: if I ask about what I see, reply [answer] and answer from the photo."

    /** A relay follow-up resends the conversation's photo with this note; [camera] stays open (PHOTO_RESENT_NOTE). */
    const val PHOTO_RESENT_NOTE =
        "Here again is the photo my glasses camera took earlier in this conversation. If my new question is about " +
            "something else I'm looking at now, reply [camera]."

    /** Relay decision turns end with this line ([splitHeard] takes it off before parsing or speaking). */
    const val HEARD_INSTRUCTION =
        "After your reply, on a separate last line, write [heard] and their question as you heard it, in the language " +
            "they spoke. That line is never read out."

    private val HEARD_LINE = Regex("""\n?[ \t]*\[\s*heard\s*][^\n]*\s*$""", RegexOption.IGNORE_CASE)
    private val HEARD_TAG = Regex("""^\[\s*heard\s*]\s*""", RegexOption.IGNORE_CASE)

    /** The reply without its `[heard]` line, and the question as the model heard it (null without the line). */
    fun splitHeard(reply: String): Pair<String, String?> {
        val match = HEARD_LINE.find(reply) ?: return reply to null
        val heard = match.value.trim().replaceFirst(HEARD_TAG, "").trim()
        return reply.removeRange(match.range).trimEnd() to heard.ifBlank { null }
    }

    /** Answer-turn note carrying what a web search found (Android: ImageQuestionDefaults.webResultsInstruction). */
    fun webResultsInstruction(answer: String?, snippets: List<String>, infoBox: String?): String = buildString {
        append("A web search for their question found the following. Using the current local time you were given to pick ")
        append("what is next or latest, answer their question from it in one or two ")
        append("short sentences, in the language they spoke. If it doesn't contain the answer, say you couldn't find ")
        append("it; never offer to look it up. Keep numbers and units as written; a temperature written without a unit is ")
        append("just \"degrees\".\n")
        answer?.let { append("Search summary: ").append(it).append('\n') }
        infoBox?.let { append("Info box:\n").append(it).append('\n') }
        snippets.forEachIndexed { i, s -> append("Result ${i + 1}: ").append(s).append('\n') }
    }.trimEnd()

    /**
     * Answer-turn note for a `[search]` question where the app cannot search the web (iOS today): the model answers
     * from what it knows and says plainly when the answer needs live data it cannot check.
     */
    const val NO_WEB_ACCESS_INSTRUCTION =
        "They asked for something that may need current information from the internet, but you cannot search the web " +
            "right now. Answer from what you know in one or two short sentences, in the language they spoke. If the answer " +
            "depends on live data (weather, news, prices, scores, schedules, traffic), say in one short sentence that you " +
            "can't check that right now; never make up current values."

    /** "Current local time: Wednesday 2026-11-25 20:41 (America/Sao_Paulo), device region BR." */
    fun currentContextInstruction(stamp: String, zoneId: String, region: String?): String {
        val place = region?.takeIf { it.isNotBlank() }?.let { ", device region $it" }.orEmpty()
        return "Current local time: $stamp ($zoneId)$place."
    }
}
