package com.fersaiyan.cyanbridge.shared.assistant

/**
 * Decision layer for glasses spoken questions. The model hears the recording (bare audio, system
 * instructions from ImageQuestionDefaults.spokenDecisionInstruction) and begins its reply with one tag,
 * so the app can act as soon as the tag is written:
 *
 *   [answer] <answer>   [camera]   [search] <query>   [phone] <task>   [live]   [ignore]
 *
 * and, only while the plugin is on in Plugins (the app's PluginVoiceRoutes), a native plugin's tag:
 *
 *   [walk] start|stop   [captions] start|stop   [translate] start|stop   [notes] start|stop|summary   [remind] <task>
 */
enum class SpokenRoute(val tag: String, val hasPayload: Boolean) {
    ANSWER("answer", true),
    CAMERA("camera", false),
    SEARCH("search", true),
    PHONE("phone", true),
    LIVE("live", false),
    IGNORE("ignore", false),
    WALK("walk", true),
    CAPTIONS("captions", true),
    TRANSLATE("translate", true),
    NOTES("notes", true),
    REMIND("remind", true),
    ;

    /** A native plugin's route ([PluginCommand]): offered only while that plugin is on. */
    val isPlugin: Boolean get() = this in PLUGIN_ROUTES

    companion object {
        val PLUGIN_ROUTES: Set<SpokenRoute> by lazy { setOf(WALK, CAPTIONS, TRANSLATE, NOTES, REMIND) }

        fun fromTag(tag: String): SpokenRoute? = entries.firstOrNull { it.tag == tag.trim().lowercase() }
    }
}

/** What a plugin route's payload asks for: [task] is the to-do of an `[remind]` reply. */
sealed interface PluginCommand {
    data object Start : PluginCommand
    data object Stop : PluginCommand
    data object Summary : PluginCommand
    data class Task(val task: String) : PluginCommand

    companion object {
        // The model is asked for English words, but sometimes writes them in the spoken language.
        private val STOP = Regex(
            """\b(stop|off|end|finish|pause|parar|pare|desligar|desliga|detener|deten|apagar|beenden|stopp|aus|arr[eê]te|fermer|ferma|spegni|basta)\b""",
            RegexOption.IGNORE_CASE,
        )
        /** "stopTranslation stopped.": the command word and the sentence after it sometimes come without a space. */
        private val GLUED = Regex("""(\p{Ll})(\p{Lu})""")
        private val STARTS_WITH_START = Regex("""^\W*start\b""", RegexOption.IGNORE_CASE)
        private val BARE_START_STOP = Regex("""^\s*(start|stop)\s*\.?\s*$""", RegexOption.IGNORE_CASE)
        private val SUMMARY = Regex("""\b(summar\w*|resum\w*|zusammenfass\w*|riassun\w*|r[ée]sum\w*)""", RegexOption.IGNORE_CASE)

        /**
         * The command of a plugin [route]'s [payload]; null for a route that is not a plugin's, or an `[remind]` with
         * no task. A start/stop payload that names neither starts (the tag alone asked for the plugin).
         */
        fun of(route: SpokenRoute, payload: String): PluginCommand? = when {
            !route.isPlugin -> null
            // A bare "start" / "stop" is no task (Remind Me has nothing to start).
            route == SpokenRoute.REMIND && BARE_START_STOP.matches(payload) -> null
            route == SpokenRoute.REMIND -> payload.trim().trimEnd('.').takeIf { it.isNotBlank() }?.let(::Task)
            else -> startOrStop(route, payload.replace(GLUED, "$1 $2"))
        }

        /** A leading "start" counts, whatever the sentence after it says ("start. Say stop to end it."). */
        private fun startOrStop(route: SpokenRoute, words: String): PluginCommand = when {
            STARTS_WITH_START.containsMatchIn(words) -> Start
            route == SpokenRoute.NOTES && SUMMARY.containsMatchIn(words) -> Summary
            STOP.containsMatchIn(words) -> Stop
            else -> Start
        }
    }
}

/**
 * [tagged] is false when the reply had no recognizable tag; it is then treated as an answer. [askedCamera] marks a
 * `[camera]` reply to a question that already had its photo, which is answered with that photo ([SpokenRoute.ANSWER]).
 */
data class SpokenDecision(val route: SpokenRoute, val payload: String, val tagged: Boolean, val askedCamera: Boolean = false)

object SpokenDecisionParser {
    private val LEADING_TAG = Regex("""^\s*\[\s*([A-Za-z]+)\s*]""")
    // The model sometimes appends a second tag after its answer ("[answer] … [camera]").
    private val GEMINI_LIVE = Regex("""\bgemini\s*live\b|\blive\s*mode\b""", RegexOption.IGNORE_CASE)
    private val TAG_ALTERNATION = SpokenRoute.entries.joinToString("|") { it.tag }
    private val ANY_TAG = Regex("""\s*\[\s*(?:$TAG_ALTERNATION)\s*]\s*""", RegexOption.IGNORE_CASE)
    // A second tag that lost its "[" at the start of a line (Device Run / AVD, 2026-11-23: "[camera]\nanswer] The socks
    // …", "[search] …\nanswer> The capital …").
    private val BARE_TAG = Regex("""(?m)^[ \t]*(?:$TAG_ALTERNATION)[ \t]*[\]>:][ \t]*""", RegexOption.IGNORE_CASE)
    private val TAG_WORDS = SpokenRoute.entries.map { it.tag }
    private val LONGEST_TAG = TAG_WORDS.maxOf { it.length }
    // A reply that is nothing but a request for Live, without the brackets (GGUF Gemma 4 E2B on the AVD, 2026-12-04:
    // "live"). Only the whole reply counts, so an answer that merely mentions "live" stays an answer.
    private val BARE_LIVE_REPLY = Regex("""^[\s\[(<"'*]*(?:start\s+)?(?:gemini\s+)?live(?:\s+mode)?[\s\]).>!"'*]*$""", RegexOption.IGNORE_CASE)

    /** The route once the leading tag is complete, or null while it may still be streaming in. */
    fun routeOf(prefix: String): SpokenRoute? =
        LEADING_TAG.find(prefix)?.let { SpokenRoute.fromTag(it.groupValues[1]) }

    /** True once a leading tag is closed: further text can no longer change the route. */
    fun tagClosed(prefix: String): Boolean = LEADING_TAG.containsMatchIn(prefix)

    /**
     * True when nothing useful can follow: a route without payload, or a payload route (other than
     * ANSWER, which streams to the user) whose one-line payload has ended. Generation can stop here.
     * With [photoAttached] (a photo question) `[camera]` is an answer about that photo, so it runs on too.
     */
    fun isComplete(prefix: String, photoAttached: Boolean = false): Boolean {
        // No tag or an unknown one: the reply is treated as an answer, so it must run to the end.
        val route = routeOf(prefix) ?: return false
        if (route == SpokenRoute.ANSWER || (photoAttached && route == SpokenRoute.CAMERA)) return false
        if (!route.hasPayload) return true
        val rest = prefix.substring(LEADING_TAG.find(prefix)!!.range.last + 1).trimStart()
        return rest.isNotEmpty() && (rest.contains('\n') || ANY_TAG.containsMatchIn(rest))
    }

    /**
     * The route of a complete reply. With [photoAttached] (the question came with its photo) a `[camera]` reply is an
     * answer about that photo: whatever follows the tag ("[camera]\n[answer] They are yellow.") is its text.
     */
    fun parse(reply: String, photoAttached: Boolean = false): SpokenDecision {
        val match = LEADING_TAG.find(reply)
        val route = match?.let { SpokenRoute.fromTag(it.groupValues[1]) }
        if (photoAttached && route == SpokenRoute.CAMERA) {
            return SpokenDecision(SpokenRoute.ANSWER, clean(reply.substring(match.range.last + 1)), tagged = true, askedCamera = true)
        }
        if (match == null || route == null) {
            // A tag after a stray prefix ("] [camera]", a quoted line, then "[ignore]") still decides.
            val late = ANY_TAG.find(reply)?.value?.let { tag -> SpokenRoute.fromTag(tag.trim().trim('[', ']')) }
                ?.takeUnless { photoAttached && it == SpokenRoute.CAMERA }
            return if (late != null && late != SpokenRoute.ANSWER && !late.hasPayload) {
                SpokenDecision(late, "", tagged = true)
            } else if (BARE_LIVE_REPLY.matches(reply)) {
                SpokenDecision(SpokenRoute.LIVE, "", tagged = false)
            } else {
                SpokenDecision(SpokenRoute.ANSWER, clean(reply), tagged = false)
            }
        }
        val rest = reply.substring(match.range.last + 1)
        val payload = when (route) {
            SpokenRoute.ANSWER -> clean(rest)
            // One line, up to any tag the model starts next ("[search] holidays in Brazil [answer] The next …").
            SpokenRoute.SEARCH, SpokenRoute.PHONE, SpokenRoute.WALK, SpokenRoute.CAPTIONS, SpokenRoute.TRANSLATE,
            SpokenRoute.NOTES, SpokenRoute.REMIND -> rest.trimStart().lineSequence().firstOrNull().orEmpty()
                .let { line -> ANY_TAG.find(line)?.let { line.substring(0, it.range.first) } ?: line }
                .let(::clean)
                .let { line -> if (route == SpokenRoute.SEARCH) searchQuery(line) else gluedSentenceCut(line) }
            else -> ""
        }
        // "Open Gemini Live" is a request for Live, which the model sometimes files as a phone task.
        if (route == SpokenRoute.PHONE && GEMINI_LIVE.containsMatchIn(payload)) return SpokenDecision(SpokenRoute.LIVE, "", tagged = true)
        return SpokenDecision(route, payload, tagged = true)
    }

    /**
     * The payload line cut where more text was glued onto it without a line break (the relay model on follow-up
     * turns, 2026-12-02: "US federal minimum wage 2026The current US federal minimum wage is $7.25 per hour",
     * "current US Secretary of State 2026Office of the Secretary of State current holder"): a lowercase letter or digit
     * directly followed by a capitalised sentence-starting word and more text, or a digit directly followed by a
     * capitalised word. Other capitals inside a word ("iPhone", "McDonald's", "YouTube", "LinkedIn") are kept, and a
     * cut must leave at least two words.
     */
    fun gluedSentenceCut(line: String): String {
        val cut = sequenceOf(GLUED_SENTENCE, GLUED_AFTER_DIGIT)
            .flatMap { it.findAll(line) }
            .map { it.range.first + 1 }
            .filter { at -> line.substring(0, at).trim().split(WHITESPACE).size >= 2 }
            .minOrNull() ?: return line
        return line.substring(0, cut).trimEnd()
    }

    /** A `[search]` payload: [gluedSentenceCut], then at most [MAX_QUERY_WORDS] words and [MAX_QUERY_CHARS] characters. */
    fun searchQuery(line: String): String {
        val words = gluedSentenceCut(line).split(Regex("\\s+")).filter { it.isNotEmpty() }.take(MAX_QUERY_WORDS)
        val query = StringBuilder()
        for (word in words) {
            if (query.length + word.length + 1 > MAX_QUERY_CHARS) break
            if (query.isNotEmpty()) query.append(' ')
            query.append(word)
        }
        return query.toString()
    }

    private const val MAX_QUERY_WORDS = 12
    private const val MAX_QUERY_CHARS = 120
    private val SENTENCE_STARTERS = listOf(
        // English, then Portuguese and Spanish: words that begin an answer sentence. Short ambiguous ones ("A",
        // "I", "In", "O", "As") are left out: "LinkedIn", "iOS".
        "The", "This", "That", "These", "Those", "It", "Its", "It's", "There", "They", "He", "She", "We", "You", "Yes",
        "Os", "Em", "Esse", "Essa", "Este", "Esta", "Isso", "Hoje", "Ele", "Ela", "Eles", "Elas", "Sim",
        "El", "La", "Los", "Las", "Hay", "Es", "Esto",
    )
    private val WHITESPACE = Regex("\\s+")
    private val GLUED_AFTER_DIGIT = Regex("\\p{N}\\p{Lu}\\p{Ll}{2,}")
    private val GLUED_SENTENCE = Regex(
        "[\\p{Ll}\\p{N}](?:${SENTENCE_STARTERS.joinToString("|") { Regex.escape(it) }})\\s+\\S+\\s+\\S+",
    )

    /** Removes stray tags anywhere in the text (an answer must never speak "[camera]"). */
    fun clean(text: String): String = removeTags(text).trim()

    private fun removeTags(text: String): String =
        ANY_TAG.replace(BARE_TAG.replace(text, ""), " ").replace(Regex("[ \\t]{2,}"), " ")

    /** A tag that may still be streaming in at the end of the text ("[", "[cam"). */
    private val PARTIAL_TAG = Regex("""\[\s*[A-Za-z]{0,$LONGEST_TAG}$""")
    private val PARTIAL_BARE_TAG = Regex("""(^|\n)[ \t]*([A-Za-z]{1,$LONGEST_TAG})[ \t]*$""")

    /**
     * The speakable answer of a reply that is still streaming: the text after its leading tag, without stray tags.
     * A tag that may still be coming and trailing whitespace are held back, so each call only extends the previous
     * result (the caller speaks the new end). Empty while the leading tag is incomplete. [complete]: the reply has
     * ended, so a last word is no longer held back as a possible tag.
     */
    fun speakablePrefix(prefix: String, complete: Boolean = false): String {
        val start = prefix.trimStart()
        val body = if (start.startsWith("[")) {
            val tag = LEADING_TAG.find(start) ?: return ""
            start.substring(tag.range.last + 1)
        } else {
            start
        }
        var settled = PARTIAL_TAG.find(body)?.let { body.substring(0, it.range.first) } ?: body
        // A tag word starting a line may still become a bare tag ("answer]").
        if (!complete) {
            PARTIAL_BARE_TAG.find(settled)?.takeIf { m -> TAG_WORDS.any { it.startsWith(m.groupValues[2].lowercase()) } }
                ?.let { settled = settled.substring(0, it.range.first + it.groupValues[1].length) }
        }
        return removeTags(settled).trimStart().trimEnd()
    }
}
