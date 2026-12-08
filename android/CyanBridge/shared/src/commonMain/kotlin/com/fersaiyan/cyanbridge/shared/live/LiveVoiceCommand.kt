package com.fersaiyan.cyanbridge.shared.live

/**
 * Recognizes a spoken "start Live" command in a voice-question transcript ("Hey Cyan, modo live").
 *
 * Android does not match phrases: its decision model routes such an utterance with a `[live]` tag
 * (SpokenDecisionParser also maps "[phone] … Gemini Live / live mode" to LIVE). The iOS voice
 * question has only the on-device transcript, so this short matcher stands in for that route. It
 * accepts short commands only (at most [MAX_COMMAND_WORDS] words besides the wake word) and never
 * questions about Live ("o que é o modo live?").
 */
object LiveVoiceCommand {
    const val MAX_COMMAND_WORDS = 8

    /** Words of the wake phrase the transcript may still contain ("hey cyan", "ei cyan"). */
    private val WAKE_WORDS = setOf("hey", "hei", "ei", "ey", "oi", "ok", "okay", "cyan", "cian", "saian", "sayan", "siane")

    /** How speech recognizers write "live" in a Portuguese/Spanish sentence. */
    private val LIVE_WORDS = setOf("live", "laive", "laiv", "lives", "laif", "laife", "life")

    private val MODE_WORDS = setOf("modo", "mode", "modus", "modalita", "modalidade")

    private val START_VERBS = setOf(
        "start", "open", "begin", "launch", "turn", "enable", "activate", "go",
        "iniciar", "inicia", "inicie", "abrir", "abre", "abra", "ativar", "ativa", "ative", "ligar", "liga", "ligue",
        "comecar", "comeca", "comece", "entrar", "entra", "entre", "usar",
        "activar", "activa", "active", "empezar", "empieza", "arrancar", "pon", "poner",
        "starte", "starten", "offne", "oeffne", "aktiviere",
        "lance", "lancer", "demarre", "demarrer", "ouvre", "ouvrir",
        "avvia", "avviare", "apri", "attiva",
    )

    private val QUESTION_WORDS = setOf(
        "what", "how", "why", "when", "como", "qual", "quando", "porque", "cual", "cuando", "warum", "wie",
        "pourquoi", "comment", "quand", "perche", "cosa", "quanto", "cuanto",
    )

    fun isStartLive(transcript: String?): Boolean {
        val raw = transcript?.trim().orEmpty()
        if (raw.isEmpty() || raw.endsWith("?")) return false
        val words = normalize(raw).filterNot { it in WAKE_WORDS }
        if (words.isEmpty() || words.size > MAX_COMMAND_WORDS) return false
        if (words.any { it in QUESTION_WORDS }) return false
        val pairs = words.zipWithNext()
        if (pairs.any { (a, b) -> (a == "o" && b == "que") || (a == "que" && (b == "e" || b == "es")) }) return false

        // "modo live", "live mode", "mode live", "live modus"
        if (pairs.any { (a, b) -> (a in MODE_WORDS && b in LIVE_WORDS) || (a in LIVE_WORDS && b in MODE_WORDS) }) return true
        // "modo ao vivo", "modo en vivo", "modo vivo"
        val modeIndex = words.indexOfFirst { it in MODE_WORDS }
        if (modeIndex >= 0 && words.drop(modeIndex + 1).take(2).contains("vivo")) return true
        // "gemini live"
        if (pairs.any { (a, b) -> a == "gemini" && b in LIVE_WORDS }) return true
        // "start live", "inicia o live", "abre o gemini live", "turn on live"
        words.forEachIndexed { index, word ->
            if (word in START_VERBS && words.drop(index + 1).take(3).any { it in LIVE_WORDS }) return true
        }
        // Just "live" (after the wake word): "Hey Cyan, live."
        return words.size == 1 && words[0] in LIVE_WORDS
    }

    /** Lowercase words without accents or punctuation. */
    fun normalize(text: String): List<String> = buildString {
        for (ch in text.lowercase()) append(FOLD[ch] ?: if (ch.isLetterOrDigit()) ch else ' ')
    }.split(' ').filter { it.isNotBlank() }

    private val FOLD: Map<Char, Char> = buildMap {
        "áàâãäå".forEach { put(it, 'a') }
        "éèêë".forEach { put(it, 'e') }
        "íìîï".forEach { put(it, 'i') }
        "óòôõö".forEach { put(it, 'o') }
        "úùûü".forEach { put(it, 'u') }
        put('ç', 'c')
        put('ñ', 'n')
        put('ß', 's')
        put('-', ' ')
    }
}
