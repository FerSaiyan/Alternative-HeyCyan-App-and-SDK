package com.fersaiyan.cyanbridge.shared.assistant

/**
 * The explicit photo command: a transcript that STARTS with a photo keyword ("Hey Cyan, foto, o que é isso?",
 * "olhe e me diz a validade", "read this label", "mira, ¿qué es?") always takes one glasses photo and is answered
 * about it; no model decides. Only the start counts, so "eu vi uma foto ontem" and "tirei uma foto, quando foi isso?"
 * are ordinary questions.
 *
 * Keywords (case- and accent-insensitive; "vê" and "cámara" need their accent, since "ve" and "câmara" mean other
 * things):
 * - pt-BR: foto, olhe, olha, veja, vê, câmera, observe, procure, detecte, identifique, analise, examine, encontre, leia,
 *   imagem;
 * - en: photo, picture, look, camera, observe, find, search, detect, identify, analyze/analyse, examine, scan, read;
 * - es: foto, mira, cámara, observa, busca, detecta, identifica, analiza, examina, encuentra, lee;
 * - the user's own photo keywords ([VoiceShortcutBook]), matched first, longest first.
 *
 * Not a photo command ([Web] instead, answered without a photo): a search verb with a web target ("procure na internet o
 * horário do jogo", "search online for flights", "busca en google …", "pesquise …"), "look up …", "find out …". Also not:
 * "read me a story" / "leia uma história" (read + an indefinite article) and "leia minhas mensagens" (the user's
 * messages, a local intent).
 *
 * The question: after a noun keyword (foto, photo, câmera …), and after a look verb followed by punctuation or "e"/"and"/
 * "y" ("olha, o que é isso"), the keyword is taken off; action verbs keep the whole sentence ("procure as chaves",
 * "veja se tem pão vencido"). Nothing left means the default image question ([Photo.question] null).
 */
object ExplicitPhotoCommand {
    sealed interface Match

    /** [keyword] as matched (for the log); [question] null when nothing follows it. */
    data class Photo(val keyword: String, val question: String?, val custom: Boolean = false) : Match

    /** A request to search the web ("procure na internet …"): never a photo. */
    data class Web(val keyword: String) : Match

    private enum class Kind { NOUN, LOOK, ACTION, SEARCH, READ }

    private class Keyword(val kind: Kind, val accented: String? = null)

    private val KEYWORDS: Map<String, Keyword> = buildMap {
        listOf("foto", "photo", "picture", "camera", "imagem", "pic", "fotografia").forEach { put(it, Keyword(Kind.NOUN)) }
        put("camara", Keyword(Kind.NOUN, accented = "cámara"))
        listOf("olhe", "olha", "veja", "look", "mira").forEach { put(it, Keyword(Kind.LOOK)) }
        put("ve", Keyword(Kind.LOOK, accented = "vê"))
        listOf(
            "observe", "observa", "detecte", "detect", "detecta", "identifique", "identify", "identifica",
            "analise", "analyze", "analyse", "analiza", "examine", "examina", "scan",
        ).forEach { put(it, Keyword(Kind.ACTION)) }
        listOf("procure", "procura", "encontre", "encontra", "find", "search", "busca", "busque", "encuentra")
            .forEach { put(it, Keyword(Kind.SEARCH)) }
        listOf("leia", "read", "lee", "leeme", "lea").forEach { put(it, Keyword(Kind.READ)) }
    }

    /** Verbs that only ever mean searching the web: never a photo. */
    private val WEB_ONLY = setOf("pesquise", "pesquisa", "pesquisar", "googla", "google", "googlea")

    /** Web targets after any keyword (accent-free word sequences): "olha na internet …", "mira en google …". */
    private val WEB_PHRASES: List<List<String>> = listOf(
        "na web", "na internet", "na net", "no google", "na rede", "pela internet", "online", "on line", "on the web",
        "on the internet", "on google", "the web", "the internet", "en la web", "en internet", "en google", "en la red",
        "por internet",
    ).map { it.split(' ') }

    /** Also web targets, after a search or read verb only: bare words, places nearby and news. */
    private val WEB_WORDS: List<List<String>> = listOf(
        "google", "web", "internet", "perto de mim", "aqui perto", "por perto", "near me", "nearby", "cerca de mi",
        "cerca de aqui", "noticias", "news",
    ).map { it.split(' ') }

    /** Indefinite articles after a read verb, per language: "read me a story" is not about something in view. */
    private val INDEFINITE = mapOf(
        "read" to setOf("a", "an", "some"),
        "leia" to setOf("um", "uma", "uns", "umas"),
        "lee" to setOf("un", "una", "unos", "unas"),
        "leeme" to setOf("un", "una", "unos", "unas"),
        "lea" to setOf("un", "una", "unos", "unas"),
    )
    private val TO_ME = setOf("me", "pra", "para", "mim", "to", "for", "mi")
    private val POSSESSIVE = setOf("minhas", "meus", "minha", "meu", "my", "mis", "mi")
    private val MESSAGE_WORDS = setOf(
        "mensagens", "mensagem", "notificacoes", "notificacao", "emails", "email", "mails", "messages", "message",
        "notifications", "texts", "mensajes", "mensaje", "notificaciones", "correos",
    )
    private val CONJUNCTIONS = setOf("e", "and", "y")
    private val OF_WORDS = setOf("de", "do", "da", "dos", "das", "of", "del")

    /** The command at the start of [transcript], or null for an ordinary question. [customKeywords]: the user's own. */
    fun parse(transcript: String, customKeywords: List<String> = emptyList()): Match? {
        val words = SpokenText.words(transcript)
        val first = SpokenText.firstContentWord(words)
        if (first >= words.size) return null
        customMatch(transcript, words, first, customKeywords)?.let { return it }
        val head = words[first]
        val two = words.getOrNull(first + 1)?.plain
        when {
            head.plain in WEB_ONLY -> return Web(head.plain)
            head.plain == "look" && two == "up" -> return Web("look up")
            head.plain == "search" && two == "up" -> return Web("search up")
            head.plain == "find" && two == "out" -> return Web("find out")
        }
        val keyword = KEYWORDS[head.plain] ?: return null
        if (keyword.accented != null && head.spoken != keyword.accented) return null
        val kind = if (head.plain == "look" && two == "for") Kind.SEARCH else keyword.kind
        val after = first + 1
        // A web target soon after any keyword ("olha na internet …"); anywhere after a search verb ("procure o horário
        // do jogo na internet").
        val broad = kind == Kind.SEARCH || kind == Kind.READ
        val webWindow = if (kind == Kind.SEARCH) words.size else minOf(words.size, after + 4)
        val targets = if (broad) WEB_PHRASES + WEB_WORDS else WEB_PHRASES
        if ((after until webWindow).any { i -> targets.any { SpokenText.startsWith(words, i, it) } }) return Web(head.plain)
        if (kind == Kind.READ && !readsSomethingInView(words, after, INDEFINITE[head.plain].orEmpty())) return null
        val question = when (kind) {
            Kind.NOUN -> if (words.getOrNull(after)?.plain in OF_WORDS) SpokenText.rest(transcript, words, first) else stripped(transcript, words, after)
            Kind.LOOK -> if (after >= words.size || SpokenText.punctuationAfter(transcript, words, first) || words[after].plain in CONJUNCTIONS) {
                stripped(transcript, words, after)
            } else {
                SpokenText.rest(transcript, words, first)
            }
            // Action verbs carry the task: the whole sentence is the question ("procure as chaves").
            Kind.ACTION, Kind.SEARCH, Kind.READ -> SpokenText.rest(transcript, words, first)
        }
        return Photo(head.spoken, question)
    }

    /** "leia isso", "read the sign": yes; "read me a story", "leia minhas mensagens": no. */
    private fun readsSomethingInView(words: List<SpokenWord>, after: Int, indefinite: Set<String>): Boolean {
        var i = after
        while (i < words.size && words[i].plain in TO_ME) i++
        val next = words.getOrNull(i)?.plain ?: return true
        if (next in indefinite) return false
        if (next in POSSESSIVE && words.getOrNull(i + 1)?.plain in MESSAGE_WORDS) return false
        if (next in MESSAGE_WORDS) return false
        return true
    }

    /** The question after the keyword at [after] - 1, without a joining "e"/"and"/"y"; null when nothing is left. */
    private fun stripped(transcript: String, words: List<SpokenWord>, after: Int): String? {
        var i = after
        if (words.getOrNull(i)?.plain in CONJUNCTIONS) i++
        return SpokenText.rest(transcript, words, i)
    }

    private fun customMatch(transcript: String, words: List<SpokenWord>, first: Int, customKeywords: List<String>): Photo? {
        val phrases = customKeywords
            .map { keyword -> keyword to SpokenText.words(keyword).map { it.plain } }
            .filter { it.second.isNotEmpty() }
            .sortedByDescending { it.second.size }
        val (keyword, phrase) = phrases.firstOrNull { SpokenText.startsWith(words, first, it.second) } ?: return null
        return Photo(keyword, stripped(transcript, words, first + phrase.size), custom = true)
    }

    /** True when [phrase] is one of the built-in keywords (a custom keyword or command must not shadow it). */
    fun isBuiltInKeyword(phrase: String): Boolean {
        val words = SpokenText.words(phrase)
        if (words.size != 1) return false
        val keyword = KEYWORDS[words[0].plain] ?: return false
        return keyword.accented == null || words[0].spoken == keyword.accented
    }
}
