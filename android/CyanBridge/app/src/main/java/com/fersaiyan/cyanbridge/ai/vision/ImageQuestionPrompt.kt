package com.fersaiyan.cyanbridge.ai.vision

import com.fersaiyan.cyanbridge.shared.assistant.SpokenRoute
import java.util.Locale

data class ImageQuestionSettings(
    val appLanguageTag: String,
    val defaultQuestion: String,
    val usesBuiltInDefault: Boolean,
)

enum class ImageQuestionRoute {
    PRO_RELAY,
    LOCAL_GEMMA,
    TASKER_GEMINI,
}

/**
 * Single source of truth for the default image question
 * ([ImageQuestionDefaults.questionForLanguage]) and its per-request
 * composition.
 *
 * - Single-shot flows (PRO_RELAY via CliRelayClient.imageQuery,
 *   LOCAL_GEMMA, TASKER_GEMINI) are strict one-turn requests and append
 *   "Answer only in X" so the model locks to the app language.
 * - Gemini Live is continuous and supports 97 languages; its
 *   systemInstruction must be permissive (default to app language but
 *   switch when the user asks). For Live callers use [baseQuestion] or
 *   [ImageQuestionPreferences.get().defaultQuestion] directly and let
 *   lib/gemini-live.ts buildLiveSystemInstruction handle language
 *   permissively. Do NOT embed the strict "Answer only in" line into the
 *   Live systemInstruction.
 */
data class ResolvedImageQuestionPrompt(
    val text: String,
) {
    fun forRoute(route: ImageQuestionRoute): String = when (route) {
        ImageQuestionRoute.PRO_RELAY,
        ImageQuestionRoute.LOCAL_GEMMA,
        ImageQuestionRoute.TASKER_GEMINI
        -> text
    }
}

object ImageQuestionDefaults {
    fun initializingLiveCueForLanguage(languageTag: String): String = when (
        Locale.forLanguageTag(languageTag).language.lowercase(Locale.ROOT)
    ) {
        "pt" -> "Inicializando o Live."
        "es" -> "Inicializando Live."
        "de" -> "Live wird initialisiert."
        "fr" -> "Initialisation de Live."
        "it" -> "Inizializzazione di Live."
        "zh" -> "正在初始化实时模式。"
        "ko" -> "라이브를 초기화하고 있습니다."
        "ru" -> "Инициализация Live."
        else -> "Initializing Live."
    }

    fun initializingLocalModelCueForLanguage(languageTag: String): String = when (
        Locale.forLanguageTag(languageTag).language.lowercase(Locale.ROOT)
    ) {
        "pt" -> "Inicializando o modelo local."
        "es" -> "Inicializando el modelo local."
        "de" -> "Lokales Modell wird initialisiert."
        "fr" -> "Initialisation du modèle local."
        "it" -> "Inizializzazione del modello locale."
        "zh" -> "正在初始化本地模型。"
        "ko" -> "로컬 모델을 초기화하고 있습니다."
        "ru" -> "Инициализация локальной модели."
        else -> "Initializing local model."
    }

    fun followUpCueForLanguage(languageTag: String): String = when (
        Locale.forLanguageTag(languageTag).language.lowercase(Locale.ROOT)
    ) {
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

    /** Spoken instead of an answer when "Answer only my voice" heard someone else. */
    fun notWearerCueForLanguage(languageTag: String): String = when (
        Locale.forLanguageTag(languageTag).language.lowercase(Locale.ROOT)
    ) {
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

    fun questionCueForLanguage(languageTag: String): String = when (
        Locale.forLanguageTag(languageTag).language.lowercase(Locale.ROOT)
    ) {
        "pt" -> "Pergunte."
        "es" -> "Pregunta."
        "de" -> "Frag."
        "fr" -> "Demandez."
        "it" -> "Chiedi."
        "zh" -> "请提问。"
        "ko" -> "질문하세요."
        "ru" -> "Спросите."
        else -> "Ask."
    }

    fun questionForLanguage(languageTag: String): String = when (
        Locale.forLanguageTag(languageTag).language.lowercase(Locale.ROOT)
    ) {
        "pt" -> "Dê-me uma descrição concisa da imagem"
        "es" -> "Dame una descripción concisa de la imagen"
        "de" -> "Gib mir eine kurze Beschreibung des Bildes"
        "fr" -> "Donnez-moi une description concise de l'image"
        "it" -> "Dammi una descrizione concisa dell'immagine"
        "zh" -> "请简洁地描述这张图片"
        "ko" -> "이미지를 간단히 설명해 주세요"
        "ru" -> "Дайте мне краткое описание изображения"
        else -> "Give me a concise description of the image"
    }

    fun responseLanguageInstruction(languageTag: String): String =
        "Answer only in ${languageLabel(languageTag)} ($languageTag)."

    /**
     * System instruction for a spoken question sent to the model as bare audio (optionally after the
     * glasses photo), with no text in the user turn. Instruction text after the audio ("answer the
     * question in the attached audio") made Gemma 4 E2B reply that no audio was attached; this layout
     * removed those refusals and the question rewrite on the Fold6 (QuestionPromptProbeTest, variant g).
     * [allowQuestionEcho] drops the "never repeat their words" rule for turns that must write the
     * question down (the decide-once routing turn).
     */
    fun spokenQuestionInstruction(languageTag: String, allowQuestionEcho: Boolean = false): String = buildString {
        append("You are the voice assistant in the user's smart glasses. Their message is a recording of their voice, ")
        append("sometimes with a photo from the glasses camera. Reply to what they said, in the language they spoke (if ")
        append("unsure, in ${languageLabel(languageTag)}). ")
        if (!allowQuestionEcho) append("Never repeat their words. ")
        append("Use the photo only when they refer to something they see.")
    }

    /**
     * Route tags the spoken-question decision turn starts with (shared/assistant/SpokenDecision.kt). Kept in sync with
     * tools/benchmarks/eval_spoken_route_tags.py (ROUTES_TIGHT_MID3), where it is scored on the host. 2026-12-01 trim
     * (~/nvme_tmp/smart-prompt-trim-20261130): system turn 622 -> 551 Gemma tokens; same 162 recordings, greedy, with
     * day counts expected on [search]: voice 98 -> 116/144, photo 123 -> 132/162, no-phone voice 98 -> 115/144, no-phone
     * photo 125 -> 139/162. The model reads the weekday off the clock line but miscounts days (0 right on the host), so
     * counting days goes to the web. The examples carry [ignore]/[live] (without them ignore fell to 1-3/15). The search
     * query is asked in English for DuckDuckGo Search Assist (ai/search/WebSearchAssist.kt).
     */
    const val SPOKEN_DECISION_ROUTES =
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
     * Without the Local Agent and with Remind Me off, nothing can set an alarm, timer or reminder: the model says so and
     * points to the plugin instead of claiming it did (Chats 2026-12-11: "I've set a reminder" with nothing scheduled).
     * Removed while Remind Me is on ([spokenDecisionRoutes]). Same text as shared SpokenDecisionInstructions.
     */
    const val REMIND_ME_OFF_NOTE =
        "You can't set alarms, timers or reminders: if asked, say they can turn on Remind Me in Plugins."

    /** The [phone] route line of [SPOKEN_DECISION_ROUTES]. */
    private const val PHONE_ROUTE_LINE =
        "[phone] then the task in one short sentence: do something on their phone (open an app, play music, call, send a message, set a timer, alarm or reminder, turn something on or off, navigate).\n"

    /**
     * [SPOKEN_DECISION_ROUTES] without the [phone] route, for users without the Local Agent
     * (`LocalAgentController.unavailableReason != null`): phone requests are answered with one sentence saying the
     * phone can't be controlled, and alarms, timers and reminders with [REMIND_ME_OFF_NOTE]. Only one of the two is the cached system turn at a time
     * ([spokenDecisionRoutes]). Scored on the host with eval_spoken_route_tags.py (prompt "routes_nophone").
     */
    val SPOKEN_DECISION_ROUTES_NO_PHONE: String = SPOKEN_DECISION_ROUTES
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

    /**
     * A native plugin the decision turn can start and stop by voice: its rule goes before the [ignore] rule and its
     * example before the Live examples, only while the plugin is on in Plugins (PluginVoiceRoutes). Kept short: each
     * one costs the small local models tokens in the cached system turn. Kept in sync with
     * tools/benchmarks/eval_spoken_route_tags.py (PLUGIN_ROUTES), where they are scored on the host.
     */
    enum class PluginRoute(
        val route: SpokenRoute,
        val rule: String,
        val example: String,
        val stopExample: String?,
        /** Named in the user turn while the plugin runs ([runningPluginsInstruction]); null: never named. */
        val runningName: String?,
    ) {
        WALK(
            SpokenRoute.WALK,
            "[walk] start or stop: Walking Aid, which describes the way ahead and warns of obstacles while they walk.\n",
            "\"Help me walk to the bus stop.\" -> [walk] start\n",
            "\"Stop the walking aid.\" -> [walk] stop\n",
            "Walking Aid",
        ),
        CAPTIONS(
            SpokenRoute.CAPTIONS,
            "[captions] start or stop: live captions of what people around them say.\n",
            "\"Turn on captions.\" -> [captions] start\n",
            "\"Stop the captions.\" -> [captions] stop\n",
            "live captions",
        ),
        TRANSLATE(
            SpokenRoute.TRANSLATE,
            "[translate] start or stop: keep translating what people around them say (one phrase to translate is [answer]).\n",
            "\"Translate what she's saying.\" -> [translate] start\n",
            "\"Stop translating.\" -> [translate] stop\n",
            "translation",
        ),
        NOTES(
            SpokenRoute.NOTES,
            "[notes] start, stop or summary: record a meeting or class and make notes of it.\n",
            "\"Take notes of this meeting.\" -> [notes] start\n",
            "\"Stop the meeting notes.\" -> [notes] stop\n",
            "meeting notes",
        ),
        REMIND(
            SpokenRoute.REMIND,
            // Natural English with 12-hour times won the host bench (2026-12-06, N2): the model copies "6 PM" far better
            // than it converts it, and structured kinds sent timed reminders to alarms on photo questions.
            "[remind] then the task in a few English words with its time as today, tomorrow or a weekday plus the time " +
                "with AM or PM, or in N minutes/hours: alarms, timers, reminders and to-dos (wake me up, set an alarm or " +
                "timer, remind me to, add to my list).\n",
            "\"Wake me up at six tomorrow.\" -> [remind] Alarm tomorrow 6 AM.\n" +
                "\"Remind me in an hour to call Ana.\" -> [remind] Call Ana in 1 hour.\n",
            null,
            null,
        ),
    }

    private const val IGNORE_RULE_START = "[ignore] alone:"
    // While Remind Me is on it owns alarms and timers: [phone] (and the no-phone answer) no longer list them, and one
    // more talk-to-others example keeps such speech on [ignore] (it drifted to the reminder tag on the host).
    private const val PHONE_TASKS_WITH_ALARMS = "call, send a message, set a timer, alarm or reminder, turn something on or off, navigate)"
    private const val PHONE_TASKS_WITHOUT_ALARMS = "call, send a message, turn something on or off, navigate)"
    private const val LAST_TALK_TO_OTHERS_EXAMPLE = "\"Pedro, pass me the salt.\" -> [ignore]\n"
    private const val EXTRA_IGNORE_EXAMPLE = "\"Mom, can you hand me my jacket?\" -> [ignore]\n"
    private const val LIVE_EXAMPLE_START = "\"Can you start Gemini Live?\" -> [live]\n"

    /**
     * The user-turn line naming the plugins running now (after the clock), or null when none is. Without it Gemma 4
     * E2B almost never routed a "stop" to its plugin (host 2026-12-05: stop rows 0-2/9 per plugin, with it 5-9/9).
     * It is not in the cached system turn, so it costs no prefill.
     */
    fun runningPluginsInstruction(running: Collection<PluginRoute>): String? =
        PluginRoute.entries.filter { it in running }.mapNotNull { it.runningName }.takeIf { it.isNotEmpty() }
            ?.joinToString(", ", prefix = "Running now: ", postfix = ".")

    /**
     * The route list of a decision turn: with [phone] only when the Local Agent can run phone tasks, plus the rule and
     * example of each plugin in [plugins] (in [PluginRoute] order, so one setup always gives the same text and the same
     * prefill-cache key), and one "stop" example for the first plugin that has one.
     */
    fun spokenDecisionRoutes(phoneTasks: Boolean, plugins: Set<PluginRoute> = emptySet()): String {
        val base = if (phoneTasks) SPOKEN_DECISION_ROUTES else SPOKEN_DECISION_ROUTES_NO_PHONE
        val on = PluginRoute.entries.filter { it in plugins }
        if (on.isEmpty()) return base
        check(IGNORE_RULE_START in base && LIVE_EXAMPLE_START in base)
        val examples = on.joinToString("") { it.example } + on.firstNotNullOfOrNull { it.stopExample }.orEmpty()
        val routes = base
            .replace(IGNORE_RULE_START, on.joinToString("") { it.rule } + IGNORE_RULE_START)
            .replace(LIVE_EXAMPLE_START, examples + LIVE_EXAMPLE_START)
        if (PluginRoute.REMIND !in plugins) return routes
        check(LAST_TALK_TO_OTHERS_EXAMPLE in routes)
        return routes
            .replace(PHONE_TASKS_WITH_ALARMS, PHONE_TASKS_WITHOUT_ALARMS)
            .replace(" $REMIND_ME_OFF_NOTE", "")
            .replace(LAST_TALK_TO_OTHERS_EXAMPLE, LAST_TALK_TO_OTHERS_EXAMPLE + EXTRA_IGNORE_EXAMPLE)
    }

    /**
     * A photo question decided with [SPOKEN_DECISION_ROUTES] (the photo button with the SMART decision): the system
     * turn is the spoken questions' one (kept identical for LiteRT-LM's prefill cache), and this note goes right after
     * the photo in the user turn (LiteRtLocalInferenceEngine), when the photo is in before the decision. Gemma 4 E2B
     * still begins most replies about what they see with [camera] and then answers ("[camera]\n[answer] They are
     * yellow."); the app treats that [camera] as an answer about this photo. Scored on the host with
     * tools/benchmarks/eval_spoken_route_tags.py --mode image (prompt "routes_after").
     */
    const val PHOTO_QUESTION_NOTE =
        "Here is the photo my glasses camera took for this question, so you can see what I'm looking at. Don't reply " +
            "[camera]: if I ask about what I see, reply [answer] and answer from the photo."

    /**
     * A Pro follow-up: the relay keeps no conversation, so the conversation's photo is sent again with the new
     * recording (turn_note). Unlike [PHOTO_QUESTION_NOTE] it leaves [camera] open for something new.
     */
    const val PHOTO_RESENT_NOTE =
        "Here again is the photo my glasses camera took earlier in this conversation. If my new question is about " +
            "something else I'm looking at now, reply [camera]."

    fun checkingWebCueForLanguage(languageTag: String): String = when (
        Locale.forLanguageTag(languageTag).language.lowercase(Locale.ROOT)
    ) {
        "pt" -> "Vou pesquisar."
        "es" -> "Voy a buscarlo."
        "de" -> "Ich schaue nach."
        "fr" -> "Je vérifie."
        "it" -> "Controllo."
        "zh" -> "我查一下。"
        "ko" -> "찾아볼게요."
        "ru" -> "Сейчас проверю."
        else -> "Let me check."
    }

    /** Answer-turn note carrying what a web search found (an AI summary and/or result snippets). */
    fun webResultsInstruction(answer: String?, snippets: List<String>, infoBox: String? = null): String = buildString {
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
     * Spoken (without a model turn) when the web search for a `[search]` question could not run;
     * [offline] when the results page failed to load.
     */
    fun webSearchFailedCueForLanguage(languageTag: String, offline: Boolean): String = when (
        Locale.forLanguageTag(languageTag).language.lowercase(Locale.ROOT)
    ) {
        "pt" -> if (offline) "Não consegui pesquisar na web: sem conexão com a internet." else "Não consegui pesquisar na web agora. Tente mais tarde."
        "es" -> if (offline) "No pude buscar en la web: no hay conexión a internet." else "No pude buscar en la web ahora. Inténtalo más tarde."
        "de" -> if (offline) "Ich konnte nicht im Web suchen: keine Internetverbindung." else "Ich konnte gerade nicht im Web suchen. Versuch es später noch einmal."
        "fr" -> if (offline) "Je n'ai pas pu chercher sur le web : pas de connexion internet." else "Je n'ai pas pu chercher sur le web pour l'instant. Réessayez plus tard."
        "it" -> if (offline) "Non ho potuto cercare sul web: nessuna connessione a internet." else "Non ho potuto cercare sul web adesso. Riprova più tardi."
        "zh" -> if (offline) "无法进行网络搜索：没有网络连接。" else "现在无法进行网络搜索，请稍后再试。"
        "ko" -> if (offline) "웹 검색을 할 수 없어요. 인터넷에 연결되어 있지 않습니다." else "지금은 웹 검색을 할 수 없어요. 나중에 다시 시도해 주세요."
        "ru" -> if (offline) "Не удалось выполнить поиск: нет подключения к интернету." else "Сейчас не удалось выполнить поиск в интернете. Попробуйте позже."
        else -> if (offline) "I couldn't search the web: there's no internet connection." else "I couldn't search the web right now. Please try again later."
    }

    /** Spoken (without a model turn) when the web search ran and found nothing to answer from. */
    fun webSearchEmptyCueForLanguage(languageTag: String): String = when (
        Locale.forLanguageTag(languageTag).language.lowercase(Locale.ROOT)
    ) {
        "pt" -> "Pesquisei na web, mas não encontrei uma resposta para isso."
        "es" -> "Busqué en la web, pero no encontré una respuesta."
        "de" -> "Ich habe im Web gesucht, aber keine Antwort darauf gefunden."
        "fr" -> "J'ai cherché sur le web, mais je n'ai pas trouvé de réponse."
        "it" -> "Ho cercato sul web, ma non ho trovato una risposta."
        "zh" -> "我在网上搜索了，但没有找到答案。"
        "ko" -> "웹에서 찾아봤지만 답을 찾지 못했어요."
        "ru" -> "Я поискал в интернете, но не нашёл ответа."
        else -> "I searched the web but couldn't find an answer to that."
    }

    /** Spoken when a glasses question fails before any answer (model or engine error). */
    fun questionFailedCueForLanguage(languageTag: String): String = when (
        Locale.forLanguageTag(languageTag).language.lowercase(Locale.ROOT)
    ) {
        "pt" -> "Não consegui processar essa pergunta. Tente de novo."
        "es" -> "No pude procesar esa pregunta. Inténtalo de nuevo."
        "de" -> "Ich konnte diese Frage nicht verarbeiten. Bitte versuch es noch einmal."
        "fr" -> "Je n'ai pas pu traiter cette question. Veuillez réessayer."
        "it" -> "Non sono riuscito a elaborare la domanda. Riprova."
        "zh" -> "我无法处理这个问题，请再试一次。"
        "ko" -> "질문을 처리하지 못했습니다. 다시 시도해 주세요."
        "ru" -> "Не удалось обработать вопрос. Попробуйте ещё раз."
        else -> "I couldn't process that question. Please try again."
    }

    /**
     * Offline time context for questions like "what day is it" or "how many days until Christmas"
     * (local models have no clock). Region comes from the device locale; no location is used.
     */
    fun currentContextInstruction(
        now: java.time.ZonedDateTime = java.time.ZonedDateTime.now(),
        region: String = Locale.getDefault().country,
    ): String {
        val stamp = now.format(java.time.format.DateTimeFormatter.ofPattern("EEEE yyyy-MM-dd HH:mm", Locale.US))
        val place = region.takeIf { it.isNotBlank() }?.let { ", device region $it" }.orEmpty()
        return "Current local time: $stamp (${now.zone.id})$place."
    }

    private fun languageLabel(languageTag: String): String =
        Locale.forLanguageTag(languageTag)
            .getDisplayLanguage(Locale.ENGLISH)
            .ifBlank { languageTag }
}

object ImageQuestionPromptResolver {
    /**
     * Strict single-shot prompt: base question + "Answer only in X".
     * Use for CliRelayClient.imageQuery and local single-turn models.
     * For Gemini Live systemInstruction use [baseQuestion] instead so
     * Live can switch to any of its 97 languages on request.
     */
    fun resolve(
        settings: ImageQuestionSettings,
        userQuestion: String?,
    ): ResolvedImageQuestionPrompt {
        val languageTag = settings.appLanguageTag.ifBlank { "en" }
        val question = baseQuestion(settings, userQuestion)
        return ResolvedImageQuestionPrompt(
            text = "$question\n\n${ImageQuestionDefaults.responseLanguageInstruction(languageTag)}",
        )
    }

    /**
     * Base question without language lock — single source for Live's
     * default image question. Live's systemInstruction adds a permissive
     * language instruction separately (see lib/gemini-live.ts).
     */
    fun baseQuestion(
        settings: ImageQuestionSettings,
        userQuestion: String?,
    ): String {
        val languageTag = settings.appLanguageTag.ifBlank { "en" }
        return userQuestion?.trim().takeUnless { it.isNullOrBlank() }
            ?: settings.defaultQuestion.trim().ifBlank {
                ImageQuestionDefaults.questionForLanguage(languageTag)
            }
    }
}
