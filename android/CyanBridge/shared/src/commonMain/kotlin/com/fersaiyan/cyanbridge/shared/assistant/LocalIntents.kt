package com.fersaiyan.cyanbridge.shared.assistant

/**
 * Questions the phone answers itself, before any model: the time and date from the phone clock, notifications (iOS
 * apps cannot read other apps' notifications, so the answer says so) and the weather at the phone's location.
 * [language] is the language of the matched phrase ("pt", "en", "es", "de", "fr", "it"); the answer uses the app
 * language when it has the sentences, otherwise this one.
 */
sealed class LocalIntent {
    abstract val language: String

    /** For logs: "time", "date+1", "notifications", "weather:rain/tomorrow". */
    abstract val label: String

    /** The answer needs the network (and the location), so "one moment" is said first. */
    open val needsNetwork: Boolean get() = false

    data class Time(override val language: String) : LocalIntent() {
        override val label: String get() = "time"
    }

    /** [dayOffset]: 0 today, 1 tomorrow, -1 yesterday. */
    data class Date(val dayOffset: Int, override val language: String) : LocalIntent() {
        override val label: String get() = "date" + if (dayOffset == 0) "" else if (dayOffset > 0) "+$dayOffset" else "$dayOffset"
    }

    data class Notifications(override val language: String) : LocalIntent() {
        override val label: String get() = "notifications"
    }

    data class Weather(val day: WeatherDay, val focus: WeatherFocus, override val language: String) : LocalIntent() {
        override val label: String get() = "weather:${focus.name.lowercase()}/${day.name.lowercase()}"
        override val needsNetwork: Boolean get() = true
    }
}

enum class WeatherDay { NOW, TODAY, TOMORROW }

enum class WeatherFocus { GENERAL, RAIN, UMBRELLA, TEMPERATURE }

/**
 * Recognizes [LocalIntent]s in a transcript (pt, en, es; time, date and notifications also de, fr, it). A phrase must
 * be the whole question apart from polite words around it ("me diz que horas são, por favor"), so "que horas é o jogo",
 * "que horas são em Tóquio", "vai chover em São Paulo?", "vai chover essa semana?" and "que horas marca esse relógio"
 * stay with the model or the camera.
 */
object LocalIntentClassifier {
    fun classify(transcript: String): LocalIntent? {
        val words = SpokenText.words(transcript).map { it.plain }.filterNot { it in SpokenText.WAKE_WORDS }
        if (words.isEmpty()) return null
        val text = words.joinToString(" ")
        TIME.firstNotNullOfOrNull { (language, core) -> language.takeIf { matches(text, core, LEAD, COMMON_TAIL) } }
            ?.let { return LocalIntent.Time(it) }
        DATE.firstNotNullOfOrNull { (language, core) -> language.takeIf { matches(text, core, LEAD, COMMON_TAIL + DAY_WORDS) } }
            ?.let { return LocalIntent.Date(dayOffset(words), it) }
        NOTIFICATIONS.firstNotNullOfOrNull { (language, core) -> language.takeIf { matches(text, core, LEAD, COMMON_TAIL) } }
            ?.let { return LocalIntent.Notifications(it) }
        return weather(words, text)
    }

    private fun weather(words: List<String>, text: String): LocalIntent.Weather? {
        if (words.any { it in PAST_WORDS }) return null
        val language = WEATHER.firstNotNullOfOrNull { (language, core) ->
            language.takeIf { matches(text, core, LEAD + WEATHER_LEAD, COMMON_TAIL + DAY_WORDS + WEATHER_TAIL) }
        } ?: return null
        val focus = when {
            words.any { it in UMBRELLA_WORDS } || text.contains("guarda chuva") -> WeatherFocus.UMBRELLA
            words.any { w -> RAIN_STEMS.any { w.startsWith(it) } } -> WeatherFocus.RAIN
            words.any { it in TEMPERATURE_WORDS } -> WeatherFocus.TEMPERATURE
            else -> WeatherFocus.GENERAL
        }
        val day = when {
            isTomorrow(words) -> WeatherDay.TOMORROW
            words.any { it in NOW_WORDS } || words.any { w -> PRESENT_RAIN.any { w == it } } || PRESENT_STATE.containsMatchIn(text) -> WeatherDay.NOW
            else -> WeatherDay.TODAY
        }
        return LocalIntent.Weather(day, focus, language)
    }

    /** "mañana" is tomorrow, except "esta/la/por la mañana" (the morning). */
    private fun isTomorrow(words: List<String>): Boolean = words.withIndex().any { (i, w) ->
        w in setOf("amanha", "tomorrow", "morgen", "demain", "domani") ||
            (w == "manana" && words.getOrNull(i - 1) !in setOf("esta", "la", "de", "en"))
    }

    private fun dayOffset(words: List<String>): Int = when {
        isTomorrow(words) -> 1
        words.any { it in PAST_WORDS } -> -1
        else -> 0
    }

    /** True when [core] is found with only [lead] words before it and [tail] words after it. */
    private fun matches(text: String, core: Regex, lead: Set<String>, tail: Set<String>): Boolean =
        core.findAll(text).any { match ->
            val before = text.substring(0, match.range.first).split(' ').filter { it.isNotEmpty() }
            val after = text.substring(match.range.last + 1).split(' ').filter { it.isNotEmpty() }
            before.all { it in lead } && after.all { it in tail }
        }

    private fun core(pattern: String) = Regex("""(?<![a-z0-9])(?:$pattern)(?![a-z0-9])""")

    private val TIME: List<Pair<String, Regex>> = listOf(
        "pt" to core(
            "que horas sao|que hora e|que horas e|quantas horas sao|que horas tem|que horas|qual e a hora certa|" +
                "qual a hora certa|qual e a hora|qual a hora|as horas|a hora certa|a hora|horas|hora certa",
        ),
        "en" to core("what time is it|what s the time|what is the time|what time it is|what s the current time|" +
            "what is the current time|the current time|current time|the time|what time|time"),
        "es" to core("que hora es|que horas son|que hora tienes|tienes hora|cual es la hora|la hora|que hora|hora"),
        "de" to core("wie spat ist es|wie viel uhr ist es|wieviel uhr ist es|wie spat|die uhrzeit|uhrzeit"),
        "fr" to core("quelle heure est il|il est quelle heure|quelle heure il est|quelle heure|l heure"),
        "it" to core("che ore sono|che ora e|che ore e|che ora|l ora"),
    )

    private val DATE: List<Pair<String, Regex>> = listOf(
        "pt" to core(
            "que dia (da semana )?(e|sera|vai ser|foi)( hoje| amanha| ontem)?|(hoje|amanha|ontem) (e|foi|sera) que dia( da semana)?|" +
                "(qual )?(e |foi )?(a )?data de (hoje|amanha|ontem)|qual (e |foi )?(a )?data|que data (e|foi)( hoje)?|" +
                "(em )?que dia (nos )?estamos|estamos em que dia|que dia hoje|(qual )?(e )?o dia de hoje|dia de hoje|" +
                "(em )?que mes (estamos|e)|(em )?que ano (estamos|e)",
        ),
        "en" to core(
            "what day (of the week )?(is it|is today|is tomorrow|was yesterday|is it today)|what s (the date|today s date|tomorrow s date|today)|" +
                "what is (the date|today s date|tomorrow s date|today)|what date is (it|today|tomorrow)|today s date|the date|" +
                "what month is it|what year is it|the date today|what s the date tomorrow",
        ),
        "es" to core(
            "que dia (de la semana )?(es|sera|fue)( hoy| manana| ayer)?|(hoy|manana|ayer) que dia (es|sera|fue)|" +
                "que fecha es( hoy| manana)?|cual es la fecha( de hoy| de manana)?|la fecha de hoy|a que dia estamos|" +
                "a cuantos estamos|(en )?que mes estamos|(en )?que ano estamos",
        ),
        "de" to core("welcher tag ist (heute|morgen|es)|welches datum (ist heute|haben wir)|der wievielte ist heute|was fur ein tag ist heute"),
        "fr" to core(
            "quel jour (sommes nous|on est|est on|est il|serons nous demain|sera demain)|on est quel jour|" +
                "quelle est la date( d aujourd hui)?|quelle date sommes nous|on est le combien",
        ),
        "it" to core("che giorno e( oggi| domani)?|oggi che giorno e|che data e( oggi)?|quanti ne abbiamo( oggi)?"),
    )

    private val NOTIFICATIONS: List<Pair<String, Regex>> = listOf(
        "pt" to core(
            "(eu )?(tenho|tem|recebi|chegou|chegaram|ha|existe|existem) (alguma |algum |algumas |alguns |nova |novas |uma )*" +
                "(notificacao|notificacoes|mensagem|mensagens|recado|recados|email|emails|e mail|e mails|zap)( nova| novas| novo| novos)?" +
                "( pra mim| para mim| no celular| no telefone| no iphone| no whatsapp| no zap)?|" +
                "(quais|qual) (sao |e )?(as |a )?(minhas |minha )?(notificacoes|notificacao|mensagens|mensagem)( novas| nova)?|" +
                "(le|leia|ler) (as )?(minhas )?(notificacoes|mensagens)|quem (me )?(mandou|enviou) (mensagem|mensagens)|" +
                "alguma (notificacao|mensagem)( nova)?|(minhas )?notificacoes|chegou (alguma )?(coisa|mensagem|notificacao)( pra mim)?",
        ),
        "en" to core(
            "(do|did) i (have|get|got) (any )?(new )?(notifications|notification|messages|message|texts|text|emails|email)|" +
                "(any|got any) (new )?(notifications|messages|texts)( for me)?|(read|check)( me)? my (new )?(notifications|messages|texts|emails)|" +
                "what are my (notifications|messages)|who (texted|messaged) me|(my )?notifications",
        ),
        "es" to core(
            "(tengo|hay|me llego|me llegaron|recibi) (algun |alguna |algunos |algunas |nuevos |nuevas |un |una )*" +
                "(notificacion|notificaciones|mensaje|mensajes|correo|correos)( nuevo| nuevos| nueva| nuevas)?|" +
                "(lee|leeme|leer) (mis )?(notificaciones|mensajes)|cuales son mis (notificaciones|mensajes)|quien me escribio|(mis )?notificaciones",
        ),
        "de" to core("habe ich (neue )?(nachrichten|benachrichtigungen|mitteilungen)"),
        "fr" to core("(est ce que )?j ai des (nouveaux |nouvelles )?(messages|notifications)|ai je des (messages|notifications)"),
        "it" to core("ho (nuovi |nuove )?(messaggi|notifiche)"),
    )

    private val WEATHER: List<Pair<String, Regex>> = listOf(
        "pt" to core(
            "previsao do tempo|previsao de chuva|previsao da chuva|previsao|" +
                "como (esta|ta|vai estar|vai ficar|fica|estara|sera|vai ser|e) o (tempo|clima)|(qual )?(e )?o (tempo|clima)|tempo|clima|" +
                "vai chover|vai chuviscar|vai garoar|vai nevar|chove|esta chovendo|ta chovendo|esta garoando|ta garoando|esta nevando|" +
                "(vai ter|tem|teremos|vai cair) chuva|(chance|possibilidade) de chuva|chuva|" +
                "(eu )?(preciso|devo|tenho que) (de |levar |sair com )?(um |o )?(guarda chuva|sombrinha|casaco|blusa)|" +
                "levo (o |um )?(guarda chuva|sombrinha|casaco)|guarda chuva|sombrinha|" +
                "qual (e )?a temperatura|(a )?temperatura|quantos graus( esta| ta| faz| vai fazer| esta fazendo| ta fazendo)?|" +
                "(esta|ta|vai estar|vai fazer|faz|esta fazendo|ta fazendo|vai ficar) (muito )?(frio|calor|quente|sol|nublado|ensolarado)|" +
                "vai (esfriar|esquentar|ventar)|esta ventando|ta ventando|(vai ter|tem) sol",
        ),
        "en" to core(
            "what s the weather( like)?|what is the weather( like)?|how s the weather|how is the weather|the weather( forecast)?|" +
                "weather( forecast)?|what s the forecast|what is the forecast|the forecast|forecast|" +
                "(will|is) it (going to |gonna )?(rain|snow)|is it (raining|snowing|drizzling)|will there be rain|any rain|" +
                "chance of rain|rain|" +
                "(do|will|should) i (need|take|bring) (an |my )?(umbrella|jacket|coat)|umbrella|" +
                "what s the temperature|what is the temperature|the temperature|temperature|how (hot|cold|warm) is it|" +
                "(is|will) it (be )?(cold|hot|warm|chilly|sunny|cloudy|windy)|how many degrees( is it)?",
        ),
        "es" to core(
            "que tiempo (hace|va a hacer|hara)|como (esta|va a estar) el (tiempo|clima)|el (tiempo|clima|pronostico)( del tiempo)?|" +
                "pronostico( del tiempo)?|clima|" +
                "va a llover|llovera|esta lloviendo|llueve|va a nevar|esta nevando|(hay|habra) lluvia|lluvia|" +
                "(necesito|debo llevar|llevo) (un )?(paraguas|abrigo)|paraguas|" +
                "que temperatura hace|cual es la temperatura|(la )?temperatura|cuantos grados (hace|hay)|" +
                "(hace|va a hacer|hara) (mucho )?(frio|calor|sol|viento)|esta nublado",
        ),
    )

    /** Polite and filler words before a phrase ("você sabe …", "can you tell me …", "¿me dices …"). */
    private val LEAD = setOf(
        "voce", "vc", "ce", "sabe", "sabes", "me", "diz", "diga", "fala", "fale", "conta", "conte", "informe", "por", "favor",
        "eu", "quero", "queria", "gostaria", "de", "saber", "entao", "e", "ai", "uma", "pergunta", "pode", "poderia", "consegue",
        "dizer", "falar", "please", "so", "can", "could", "would", "you", "tell", "do", "know", "i", "want", "wanna", "to", "d",
        "like", "um", "uh", "hi", "oye", "puedes", "podrias", "decir", "decirme", "dime", "dices", "quiero", "y", "bitte",
        "sag", "mir", "weisst", "du", "dis", "moi", "tu", "sais", "dimmi", "sai", "mi", "hein", "agora", "now", "ahora",
    )

    /** Extra lead words before a weather phrase ("você acha que vai chover?", "do you know if it will rain"). */
    private val WEATHER_LEAD = setOf(
        "acha", "que", "sera", "se", "preciso", "check", "look", "up", "get", "give", "the", "if", "whether", "think",
        "what", "about", "consulta", "consultar", "ver", "veja", "olhar", "crees", "si", "necesito", "hoje", "amanha",
        "today", "tomorrow", "hoy", "manana", "aqui", "here", "la", "fora", "qual", "e", "a", "s", "it", "how", "is",
        "will", "como", "esta", "o",
    )

    /** Polite and filler words after a phrase. */
    private val COMMON_TAIL = setOf(
        "agora", "now", "right", "ahora", "por", "favor", "please", "exatamente", "exactly", "exactamente", "aqui", "here",
        "certinho", "mesmo", "ai", "jetzt", "bitte", "gerade", "maintenant", "s", "il", "te", "vous", "plait", "svp",
        "adesso", "ora", "per", "favore", "pra", "mim", "for", "me", "para", "mi", "no", "momento", "neste", "nesse",
        "currently", "atualmente", "actualmente", "hein", "ne", "eh", "then", "entao", "aca", "aqui",
    )

    private val DAY_WORDS = setOf(
        "hoje", "hj", "today", "hoy", "heute", "oggi", "aujourd", "hui", "d", "amanha", "tomorrow", "manana", "morgen",
        "demain", "domani", "ontem", "yesterday", "ayer", "gestern", "hier", "ieri", "de", "da", "do", "of", "the",
    )

    private val WEATHER_TAIL = setOf(
        "la", "fora", "outside", "out", "afuera", "fuera", "tarde", "noite", "manha", "afternoon", "evening", "morning",
        "tonight", "night", "noche", "a", "pela", "pelo", "the", "this", "in", "at", "during", "durante", "o", "dia",
        "todo", "toda", "all", "day", "mais", "later", "cedo", "early", "ainda", "still", "sim", "ou", "nao", "or", "not",
        "tambem", "also", "like", "el", "esta", "este", "em", "en", "na", "rua", "casa", "vai", "will", "it", "be", "is",
        "going", "to", "gonna", "e", "and", "y", "chover", "rain", "llover", "frio", "calor", "cold", "hot", "lado",
        "forecast", "previsao", "pronostico", "hoje", "de", "que", "com", "with", "con", "algum", "alguma", "any",
    )

    private val PAST_WORDS = setOf("ontem", "yesterday", "ayer", "gestern", "hier", "ieri", "anteontem", "choveu", "rained", "llovio")
    private val NOW_WORDS = setOf("agora", "now", "ahora", "fora", "outside", "afuera", "momento")
    private val PRESENT_RAIN = setOf("chovendo", "garoando", "nevando", "raining", "snowing", "drizzling", "lloviendo", "llueve", "chove")
    private val PRESENT_STATE = Regex("""\b(esta|ta) (muito )?(frio|quente|calor|nublado|ensolarado|ventando)\b|\bis it (cold|hot|warm|chilly|sunny|cloudy|windy)\b|\bhace (mucho )?(frio|calor|sol|viento)\b|\bquantos graus (esta|ta|faz)\b|\bhow (hot|cold|warm) is it\b""")
    private val UMBRELLA_WORDS = setOf("sombrinha", "umbrella", "paraguas")
    private val RAIN_STEMS = listOf("chov", "chuv", "garo", "nev", "rain", "snow", "drizzl", "llov", "lluv", "llueve")
    private val TEMPERATURE_WORDS = setOf(
        "temperatura", "temperature", "graus", "grados", "degrees", "frio", "calor", "quente", "hot", "cold", "warm",
        "chilly", "casaco", "blusa", "jacket", "coat", "abrigo", "esfriar", "esquentar",
    )
}
