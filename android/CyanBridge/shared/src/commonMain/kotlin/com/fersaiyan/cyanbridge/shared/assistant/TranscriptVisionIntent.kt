package com.fersaiyan.cyanbridge.shared.assistant

/**
 * SMART spoken questions: decides from the transcript whether a question is about what the user
 * sees, so the glasses take one photo for it ("o que estou vendo?", "read this", "¿qué es esto?",
 * "essa água é com gás?"), or is a plain question answered by voice ("qual a capital da Polônia?",
 * "que horas são?", "me conta uma piada").
 *
 * Keyword and pattern rules for pt, en, es, de, fr and it, case- and accent-insensitive:
 * - seeing, looking at, holding or pointing at something, "in front of me", "in my hand";
 * - reading or translating a visible text ("leia isso", "what does this label say");
 * - demonstratives that point at a thing ("isso", "this", "esto", "essa água", "questa bottiglia"),
 *   except before a time ("this weekend", "essa semana"), in questions about a sound ("que música é
 *   essa?") and for the verb "está" read as "esta" once accents are gone;
 * - the colour or brand of the user's own things, or with nothing named ("qual a cor da minha camisa?").
 *
 * A wrong "camera" costs a photo and a few seconds; a wrong "voice" answers without seeing.
 */
object TranscriptVisionIntent {
    /** [rule] names what matched, for the decision log; null for a voice question. */
    data class Decision(val needsCamera: Boolean, val rule: String? = null)

    fun needsCamera(transcript: String): Boolean = classify(transcript).needsCamera

    fun classify(transcript: String): Decision {
        val words = words(transcript)
        if (words.isEmpty()) return VOICE
        val text = words.joinToString(" ") { it.plain }
        PHRASES.firstOrNull { (_, pattern) -> pattern.containsMatchIn(text) }?.let { (rule, _) -> return Decision(true, rule) }
        pointingWord(words)?.let { return Decision(true, "deictic:$it") }
        attributeRule(words)?.let { return Decision(true, it) }
        expiryOfThing(words)?.let { return Decision(true, it) }
        return VOICE
    }

    /** Said when no photo arrived for a question about the view; the answer then comes by voice only. */
    fun noPhotoCue(languageTag: String): String = when (languageTag.substringBefore('-').substringBefore('_').lowercase()) {
        "pt" -> "Não consegui a foto dos óculos. Vou responder sem ela."
        "es" -> "No pude obtener la foto de las gafas. Respondo sin ella."
        "de" -> "Ich habe kein Foto von der Brille bekommen. Ich antworte ohne."
        "fr" -> "Je n'ai pas reçu la photo des lunettes. Je réponds sans."
        "it" -> "Non ho ricevuto la foto dagli occhiali. Rispondo senza."
        "zh" -> "没能拿到眼镜的照片，我直接回答。"
        "ko" -> "안경에서 사진을 받지 못했어요. 사진 없이 답할게요."
        "ru" -> "Не удалось получить фото с очков. Отвечу без него."
        else -> "I couldn't get a photo from the glasses, so I'll answer without it."
    }

    /** Said when the glasses refused the photo and report a low battery (they refuse the camera then). */
    fun lowBatteryPhotoCue(languageTag: String): String = when (languageTag.substringBefore('-').substringBefore('_').lowercase()) {
        "pt" -> "A bateria dos óculos está baixa para tirar foto. Carregue os óculos."
        "es" -> "La batería de las gafas está baja para tomar fotos. Cárgalas."
        else -> "The glasses battery is too low to take a photo. Please charge them."
    }

    /** Said when an explicit photo command ("foto") got no photo and asked nothing that could be answered without it. */
    fun photoFailedCue(languageTag: String): String = when (languageTag.substringBefore('-').substringBefore('_').lowercase()) {
        "pt" -> "Não consegui a foto dos óculos. Tente de novo."
        "es" -> "No pude obtener la foto de las gafas. Inténtalo de nuevo."
        "de" -> "Ich habe kein Foto von der Brille bekommen. Versuch es noch einmal."
        "fr" -> "Je n'ai pas reçu la photo des lunettes. Réessayez."
        "it" -> "Non ho ricevuto la foto dagli occhiali. Riprova."
        "zh" -> "没能拿到眼镜的照片，请再试一次。"
        "ko" -> "안경에서 사진을 받지 못했어요. 다시 시도해 주세요."
        "ru" -> "Не удалось получить фото с очков. Попробуйте ещё раз."
        else -> "I couldn't get a photo from the glasses. Please try again."
    }

    private val VOICE = Decision(needsCamera = false)

    /** A word as heard ([spoken], lowercase, accents kept) and for matching ([plain], accents removed). */
    private class Word(val spoken: String, val plain: String)

    /** Splits on everything but letters and digits; combining accents (decomposed text) stay in the word. */
    private fun words(transcript: String): List<Word> {
        val words = mutableListOf<Word>()
        val current = StringBuilder()
        fun endWord() {
            if (current.isEmpty()) return
            val spoken = current.toString()
            words += Word(spoken, stripAccents(spoken))
            current.clear()
        }
        for (c in transcript.lowercase()) {
            if (c.isLetterOrDigit() || c.isCombiningAccent()) current.append(c) else endWord()
        }
        endWord()
        return words
    }

    private fun Char.isCombiningAccent() = this in '\u0300'..'\u036F'

    private fun stripAccents(word: String): String = buildString(word.length) {
        for (c in word) {
            when (c) {
                'à', 'á', 'â', 'ã', 'ä', 'å' -> append('a')
                'ç' -> append('c')
                'è', 'é', 'ê', 'ë' -> append('e')
                'ì', 'í', 'î', 'ï' -> append('i')
                'ñ' -> append('n')
                'ò', 'ó', 'ô', 'õ', 'ö', 'ø' -> append('o')
                'ù', 'ú', 'û', 'ü' -> append('u')
                'ý', 'ÿ' -> append('y')
                'ß' -> append("ss")
                'œ' -> append("oe")
                'æ' -> append("ae")
                else -> if (!c.isCombiningAccent()) append(c)
            }
        }
    }

    private fun rule(name: String, pattern: String) = name to Regex(pattern)

    /** Phrases that are about the view on their own, matched on the accent-free words joined by spaces. */
    private val PHRASES: List<Pair<String, Regex>> = listOf(
        // Portuguese
        rule("pt-seeing", """\b(estou|to|tou|ta|esta|estava|tava|estamos) (vendo|olhando|enxergando|segurando|apontando|lendo)\b"""),
        rule("pt-i-see", """\bque (eu )?(vejo|enxergo|seguro)\b"""),
        rule("pt-you-see", """\b(voce|vc|ce) (ve|enxerga|consegue ver|pode ver|consegue enxergar|esta vendo|ta vendo)\b"""),
        rule(
            "pt-in-front",
            """\b(na|a|em) minha frente\b|\bna frente de mim\b|\bem frente a mim\b|\bdiante de mim\b|\bao meu redor\b|\b(a|na|em) minha volta\b|\bem volta de mim\b""",
        ),
        rule("pt-in-hand", """\b(na|em) minha mao\b|\b(nas|em) minhas maos\b|\b(tenho|tem|seguro|segurando) na mao\b"""),
        rule("pt-look", """\b(olha|olhe) (so|aqui|ai|ali)\b|\b(tira|tire|tirar|bate|bata|bater) (uma )?foto\b"""),
        rule(
            "pt-describe",
            """\bdescrev(a|e|er)\b( (pra|para) mim)?( (o que|a cena|o ambiente|o lugar|a sala|tudo|ao meu redor|isso|isto)\b|$)""",
        ),
        rule(
            "pt-read",
            """\b(leia|le|ler|traduz|traduza|traduzir)( (pra|para) mim)? (isso|isto|aqui|ai|o que|essa|esse|este|a placa|o rotulo|a etiqueta|o cardapio|o texto|a tela|o letreiro|a embalagem|o aviso|a bula|a mensagem|o papel)\b|\b(leia|le|traduz|traduza)( (pra|para) mim)?$""",
        ),
        rule(
            "pt-written",
            """\bo que (esta|ta|tem|ha) escrito\b|\bescrito (aqui|ai|ali|nisso|nessa|nesse|neste|nesta)\b|\bo que (diz|dizem|fala) (aqui|ai|ali|isso|isto|essa|esse|a placa|o rotulo|a etiqueta|o cartaz|o letreiro|a tela)\b|\bdiz aqui\b""",
        ),
        rule("pt-here", """\b(o que|que) (tem|ha) (aqui|ali|ai)\b(?! (perto|proximo|na cidade|no bairro))"""),
        // Something shown on a screen or sign in front of the user ("tem alguma coisa na TV", 2026-11-29: the model
        // decided [camera] 2.5 s later). "Canal de TV", "programação da TV" name no screen in view and stay voice.
        rule(
            "pt-screen",
            """\b(na|no|nessa|nesse|nesta|neste|dessa|desse) (tv|televisao|tela|telinha|monitor|quadro|lousa|placa|cartaz|letreiro|vitrine|painel)\b""",
        ),
        rule("pt-price", """\bquanto (custa|custam|vale|valem|sai)$"""),
        // Product labels asked about with nothing named: the thing in hand (expiry, ingredients, calories, allergens,
        // price, size, the bus in front). "Quantas calorias tem uma banana?" names a thing and stays a voice question.
        rule(
            "pt-label",
            """\b(qual|quais) (e |sao |eh )?(a |o |os |as )?(data de |prazo de )?(validade|vencimento|ingredientes|calorias|informacao nutricional|tabela nutricional|composicao|preco|tamanho|numero do onibus|linha do onibus|numero da linha)( (dele|dela|deles|delas|aqui|ai|desse produto|dessa embalagem))?$""",
        ),
        rule(
            "pt-label-bare",
            """^(a )?(data de )?(validade|vencimento)$|\bquando (vence|venceu|expira|vai vencer)( (aqui|ai|ele|ela))?$|^((o|a|os|as) [a-z]+ |isso |isto )?(ta|esta|estao|tao|ja) (ja )?(vencido|vencida|vencidos|vencidas|estragado|estragada|estragados|estragadas)( (ja|ainda))?$|\bquantas calorias (tem|ha|possui)( (aqui|ai|nele|nela))?$|\b(tem|contem|possui) (gluten|lactose|amendoim|soja|castanha|castanhas|nozes|alergenicos)( (aqui|ai|nele|nela))?$|^(e |isso e )?(sem gluten|sem lactose|vegano|vegana)$|\b(pra|para) (que|q) serve$|\bserve (pra|para) (que|q)$|\bcomo (eu )?(uso|usar|se usa|tomo|se toma)$|\bque horas? (marca|mostra|indica)\b""",
        ),
        // English
        rule("en-screen", """\bon (the|this|that) (tv|television|screen|monitor|board|whiteboard|sign|display)\b"""),
        rule("en-seeing", """\b(am i|i am|i m|im|are we|we are|we re) (looking at|seeing|holding|pointing at|staring at|watching|reading)\b"""),
        rule("en-i-see", """\bwhat (do|can) i see\b|\bwhat i (see|m seeing|am seeing|m looking at|am looking at|m holding|am holding)\b"""),
        rule("en-you-see", """\b(do|can|could) you see\b|\bwhat do you see\b"""),
        rule("en-in-front", """\bin front of (me|us)\b|\b(what s|what is|describe|look) around (me|us)\b|\bin (my|our) hands?\b"""),
        rule("en-look", """\blook(ing)? at (this|that|these|those|it|here)\b|\btake a (look|photo|picture|pic|snapshot)\b"""),
        rule(
            "en-describe",
            """\bdescribe\b( (for|to) me)?( (what|the scene|the view|the room|the place|my surroundings|the surroundings|everything|it|this|that|these|those|where)\b|$)""",
        ),
        rule(
            "en-read",
            """\b(read|translate)( me| for me| to me)? (this|that|these|those|it|here|what|aloud|out loud|the (sign|signs|label|menu|text|screen|page|board|note|letter|card|box|package|ingredients|instructions|writing|words|title|price|receipt|bill|poster|paper))\b|\b(read|translate)( it)?( (for|to) me)?$""",
        ),
        rule(
            "en-written",
            """\bwhat (does|do) (it|this|that|these|those|the (sign|label|menu|text|screen|note|letter|card|box|package|poster|board|paper)) say\b|\bwhat (is|s) written\b|\b(written|says|say) here\b""",
        ),
        rule("en-it", """\bwhat (is|s) (it|here)$|\bhow much (is|does) it( cost)?$|\bwhat (brand|colou?r|kind|type|model|size) is it$|\bover there\b"""),
        rule(
            "en-label",
            """\bwhat (are|re) the ingredients$|\bwhat (is|s) the (expiration date|expiry date|expiration|expiry|best before date|use by date|sell by date|price|size|calorie count|bus number|serving size)$|\bwhen does (it|this|that) expire$|\b(is|has) (it|this|that) (expired|gone bad|still good)$|\bis it (still good|expired|gluten free|vegan|dairy free|safe to eat)$|\bhow many calories (does it have|are in it|in it|is it|is that|does this have)$|\b(does|do) (it|they) (have|contain) (gluten|lactose|nuts|peanuts|dairy|soy|eggs|sugar|alcohol)$|\bwhat (is|s) it (for|used for)$|\bhow do (i|you) (use|take) (it|this)$|\bwhat time does the clock (say|show)$|\bwhat (bus|bus number|line) is (it|this|that)\b|^(the )?expiration date$""",
        ),
        // Spanish
        rule("es-seeing", """\b(estoy|esta|estas|estamos|estaba) (viendo|mirando|sosteniendo|sujetando|agarrando|senalando|leyendo)\b"""),
        rule("es-i-see", """\b(que|lo que) (veo|estoy viendo|miro|tengo (delante|enfrente|en la mano|en las manos))\b"""),
        rule("es-you-see", """\b(puedes|podes|consigues) ver\b|\bque ves\b|\b(ves|miras) (esto|eso|esta|este|lo que|aqui)\b"""),
        rule("es-in-front", """\b(delante|enfrente|frente|alrededor) (de|a) mi\b|\ba mi alrededor\b|\ben (mi|la) mano\b|\ben (mis|las) manos\b"""),
        rule("es-look", """\b(mira|mire) (aqui|aca)\b|\b(toma|tomar|saca|sacar|haz|hacer) una foto\b"""),
        rule("es-describe", """\bdescribe(me)?( (lo que|la escena|el lugar|mi entorno|el entorno|todo|esto|eso|lo que hay|lo que ves)\b|$)"""),
        rule(
            "es-read",
            """\b(lee|leeme|lea|leer|traduce|traduceme|traducir)( (para|a) mi)? (esto|eso|esta|este|aqui|lo que|el (cartel|letrero|texto|menu|rotulo|aviso|papel)|la (etiqueta|carta|pantalla|senal|nota|caja))\b|\b(leeme|lee|traduceme)( (para|a) mi)?$""",
        ),
        rule("es-written", """\bque (dice|pone) (aqui|ahi|alli|esto|eso|en (el|la|esta|este|esa|ese))\b|\bque (esta|hay) escrito\b"""),
        rule("es-here", """\bque hay (aqui|ahi|alli|delante|enfrente)\b(?! (cerca|en la ciudad|en el barrio))"""),
        rule("es-price", """\bcuanto (cuesta|cuestan|vale|valen)$"""),
        rule(
            "es-label",
            """\b(cual es|cuales son) (la |el |los |las )?(fecha de caducidad|caducidad|fecha de vencimiento|vencimiento|ingredientes|precio|talla|tamano|numero del autobus|linea del autobus)$|\bcuando (caduca|vence|expira)$|^((el|la|los|las) [a-z]+ )?(esta|estan|ya) (caducado|caducada|caducados|caducadas|vencido|vencida|pasado|pasada)$|\bcuantas calorias tiene$|\bque ingredientes tiene$|\btiene (gluten|lactosa|cacahuete|cacahuetes|mani|soja|frutos secos)$|\bpara que sirve$|\bcomo se usa$|\bque hora (marca|indica) el reloj$""",
        ),
        // German
        rule("de-this", """\b(was|wer) (ist|sind) (das|dies)( hier| da| fur\b|$)|\bwas kostet (das|dies)( hier| da|$)|\b(das|dies) hier\b"""),
        rule(
            "de-seeing",
            """\bwas (sehe ich|ich sehe|siehst du|halte ich|ich halte)\b|\b(siehst du|kannst du sehen)\b|\bich (halte|sehe gerade|schaue gerade)\b|\bvor mir\b|\bum mich herum\b|\bin meiner hand\b|\bin meinen handen\b""",
        ),
        rule(
            "de-read",
            """\blies( mir)? (das|dies|vor|was)\b|\bwas steht (hier|da|drauf|darauf|auf (dem|der|diesem|dieser))\b|\bubersetze?( mir)? (das|dies)\b|\bbeschreibe?( mir)? (was|die umgebung|das|meine umgebung)\b|\bmach ein foto\b""",
        ),
        // French
        rule(
            "fr-this",
            """\bqu est ce que c est( ca| ceci| cela)?$|\bc est quoi( ca| ceci| cela| ce truc| ce machin| cette chose)?$|\bqu est ce que (ca|ceci|cela)\b|\bcombien (coute|coutent) (ca|ceci|cela)\b|\bca coute combien\b""",
        ),
        rule(
            "fr-seeing",
            """\b(ce )?que je (vois|regarde|tiens)\b|\bje (regarde|tiens) quoi\b|\bque vois tu\b|\btu vois (ca|ceci|quoi)\b|\btu peux voir\b|\bdevant moi\b|\bautour de moi\b|\bdans (ma|mes) mains?\b""",
        ),
        rule(
            "fr-read",
            """\b(lis|lisez|lire|traduis|traduisez)( moi)? (ca|ceci|cela|ce texte|le panneau|l etiquette|la carte|le menu|ce qui est ecrit|ce qu il y a)\b|\bqu est ce qui est ecrit\b|\bqu est ce qu il y a (d )?ecrit\b|\bdecri(s|vez)( moi)? (ce que|ce qui|ca|ceci|la scene|l endroit|ce qu il y a)\b|\bregarde (ca|ceci|ici)\b|\bprends une photo\b""",
        ),
        // Italian
        rule(
            "it-seeing",
            """\bsto (vedendo|guardando|tenendo)\b|\b(cosa|che cosa|che) (vedo|ho in mano|ho davanti|tengo in mano)\b|\b(cosa vedi|riesci a vedere|puoi vedere)\b|\bdavanti a me\b|\bintorno a me\b|\bnella mia mano\b|\bnelle mie mani\b|\bin mano\b""",
        ),
        rule(
            "it-read",
            """\b(leggi|leggimi|traduci|traducimi)( per me)? (questo|questa|qui|qua|cosa|quello|quella|il cartello|l etichetta|il menu|il testo)\b|\b(leggimi|traducimi)$|\bcosa c e scritto\b|\bcosa dice (qui|qua|questo|questa|il cartello|l etichetta)\b|\bdescrivi(mi)? (cosa|quello|la scena|questo|l ambiente|intorno)\b|\bguarda (qui|qua)\b|\b(scatta|fai|fammi) una foto\b""",
        ),
    )

    /** Always point at a thing ("isso", "this", "esto", "ceci"); "por isso"/"por eso" mean "so". */
    private val POINTING_PRONOUNS = setOf(
        "isso", "isto", "aquilo", "disso", "disto", "daquilo", "nisso", "nisto", "naquilo",
        "esto", "eso", "aquello",
        "this", "these",
        "ceci",
    )

    /** Point at a thing before a noun, or alone at the end ("que marca é essa?"). */
    private val POINTING_DETERMINERS = setOf(
        "esse", "essa", "esses", "essas", "este", "estes", "aquele", "aquela", "aqueles", "aquelas",
        "desse", "dessa", "desses", "dessas", "deste", "desta", "destes", "destas",
        "nesse", "nessa", "nesses", "nessas", "neste", "nesta", "nestes", "nestas",
        "daquele", "daquela", "naquele", "naquela",
        "ese", "esa", "esos", "esas", "estos", "aquel", "aquella", "aquellos", "aquellas",
        "diese", "dieser", "dieses", "diesen", "diesem",
        "cette", "cet", "ces",
        "questo", "questa", "questi", "queste", "quest", "quello", "quella", "quelli",
    )

    /** English "that"/"those" also join clauses: they point only after these words or before "one"/"thing". */
    private val THAT_WORDS = setOf("that", "those")
    private val THAT_AFTER = setOf("is", "s", "was", "are", "re", "at", "read", "translate", "describe")
    private val THAT_BEFORE = setOf("one", "thing", "things", "stuff", "over")

    /** Also the verb "está"/"estás" without its accent ("como esta o tempo"). */
    private val VERB_LOOKALIKES = setOf("esta", "estas")

    /** "esta" ends a question about a thing after "é"/"es": "que planta é esta?". */
    private val IS_WORDS = setOf("e", "es", "eh", "era", "seria", "sera")

    /** Before "esta"/"estas", these make it the verb: "como está", "onde está", "ele está". */
    private val VERB_SUBJECTS = setOf(
        "como", "onde", "donde", "quanto", "cuanto", "quem", "quien", "que", "ele", "ela", "eles", "elas",
        "voce", "vc", "ce", "usted", "tu", "tudo", "todo", "isso", "eso", "ninguem", "alguem", "nadie", "alguien",
        "ja", "ya", "nao", "no", "ainda", "todavia", "eu", "yo",
    )

    /** After "esta"/"estas", these make it the verb: "está o", "está muito", "está aberta". */
    private val VERB_COMPLEMENTS = setOf(
        "o", "a", "os", "as", "um", "uma", "el", "la", "los", "las", "lo", "un", "una", "de", "do", "da", "del", "al", "ao",
        "em", "en", "no", "na", "nos", "nas", "com", "con", "sem", "sin", "para", "pra", "por", "que", "y", "e", "ou",
        "meu", "minha", "meus", "minhas", "seu", "sua", "seus", "suas", "teu", "tua", "nosso", "nossa",
        "mi", "mis", "tu", "tus", "su", "sus", "nuestro", "nuestra", "me", "te", "se", "le", "les",
        "voce", "vc", "usted", "ele", "ela", "eles", "elas",
        "muito", "muita", "mucho", "mucha", "muy", "bem", "bien", "mal", "mais", "menos", "mas", "tao", "tan",
        "bastante", "meio", "medio", "aqui", "ali", "la", "ai", "alli", "aca", "ahi", "tudo", "todo", "toda",
        "todos", "todas", "sempre", "siempre", "ainda", "todavia", "ya", "ja", "agora", "ahora", "hoje", "hoy",
        "nao", "sim", "si", "certo", "certa", "cierto", "cierta", "claro", "clara", "ok", "assim", "asi", "como",
        "onde", "donde", "longe", "lejos", "perto", "cerca",
        "bom", "boa", "bueno", "buena", "ruim", "frio", "fria", "quente", "caliente", "calor", "aberto", "aberta",
        "abierto", "abierta", "fechada", "cerrada", "pronto", "pronta", "listo", "lista", "cheio", "cheia",
        "lleno", "llena", "vazio", "vazia", "vacio", "vacia", "caro", "cara", "barato", "barata", "feliz", "triste",
        "doente", "enfermo", "enferma", "vivo", "viva", "morto", "morta", "muerto", "muerta", "forte", "fuerte",
        "fraco", "fraca", "alto", "alta", "baixo", "baixa", "bajo", "baja", "livre", "libre", "disponivel",
        "disponible", "seguro", "segura", "limpo", "limpa", "limpio", "limpia", "sujo", "suja", "sucio", "sucia",
        "lotada", "atrasada", "cansada", "ocupada", "molhada", "mojada", "quebrada", "rota", "ligada", "desligada",
        "acabada", "terminada", "errada", "nublado", "ensolarado", "soleado", "escuro", "escura", "oscuro",
        "oscura", "pesada", "leve", "nervosa", "brava", "louca", "loca",
    )

    /** Times, so "this weekend", "essa semana" and "questa sera" do not point at a thing. */
    private val TIME_WORDS = setOf(
        "semana", "semanas", "ano", "anos", "mes", "meses", "dia", "dias", "manha", "manana", "tarde", "noite",
        "noche", "madrugada", "hora", "horas", "vez", "vezes", "fim", "final", "finde", "domingo", "segunda",
        "terca", "quarta", "quinta", "sexta", "sabado", "lunes", "martes", "miercoles", "jueves", "viernes",
        "temporada", "verao", "verano", "inverno", "invierno", "outono", "otono", "primavera", "semestre",
        "momento", "epoca",
        "week", "weeks", "weekend", "year", "years", "month", "months", "morning", "afternoon", "evening",
        "night", "time", "times", "season", "summer", "winter", "spring", "fall", "autumn", "semester",
        "quarter", "monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday", "days",
        "decade", "century", "moment",
        "woche", "wochenende", "jahr", "monat", "morgen", "abend", "nacht", "mal", "jahreszeit", "sommer",
        "semaine", "annee", "mois", "matin", "soir", "soiree", "nuit", "fois", "ete", "hiver", "printemps",
        "automne", "jour", "jours",
        "settimana", "anno", "mese", "mattina", "sera", "notte", "volta", "estate", "autunno", "giorno",
        "pomeriggio", "fine",
    )

    /** A question about a sound ("que música é essa?") cannot be answered from a photo. */
    private val SOUND_WORDS = setOf(
        "musica", "cancao", "som", "barulho", "ruido", "audio", "cancion", "sonido", "voz",
        "song", "sound", "noise", "music", "tune", "melody", "voice", "podcast",
        "lied", "musik", "gerausch", "stimme", "chanson", "musique", "bruit", "canzone", "suono", "rumore",
    )

    /** Relative clauses after a demonstrative pronoun: "aquele que ganhou", "quello che hai detto". */
    private val RELATIVE_WORDS = setOf("que", "che")

    /** The first demonstrative that points at a thing, or null. */
    private fun pointingWord(words: List<Word>): String? {
        if (words.any { it.plain in SOUND_WORDS }) return null
        words.forEachIndexed { index, word ->
            val previous = words.getOrNull(index - 1)?.plain
            val next = words.getOrNull(index + 1)?.plain
            if (next != null && next in TIME_WORDS) return@forEachIndexed
            val points = when (word.plain) {
                in POINTING_PRONOUNS -> previous != "por"
                in THAT_WORDS -> previous in THAT_AFTER || next in THAT_BEFORE
                in VERB_LOOKALIKES -> isDemonstrativeEsta(word, previous, next)
                in POINTING_DETERMINERS -> next !in RELATIVE_WORDS && !(word.plain == "este" && previous in EAST_BEFORE)
                else -> false
            }
            if (points) return word.plain
        }
        return null
    }

    /** "al este", "el este": the east, not "this". */
    private val EAST_BEFORE = setOf("al", "el", "del", "ao", "do", "o")

    /** "esta"/"estas" as "this": never when spoken with the accent (the verb "está"). */
    private fun isDemonstrativeEsta(word: Word, previous: String?, next: String?): Boolean {
        if (word.spoken != word.plain) return false
        if (next == null) return previous in IS_WORDS
        if (previous != null && previous in VERB_SUBJECTS) return false
        if (next in VERB_COMPLEMENTS) return false
        // Gerunds ("está chovendo", "está lloviendo") and masculine participles ("está atrasado"): a
        // feminine "esta" never comes before a masculine noun.
        return !(next.endsWith("ndo") || next.endsWith("ado") || next.endsWith("ido") || next.endsWith("ados") || next.endsWith("idos"))
    }

    private val ATTRIBUTE_WORDS = setOf(
        "cor", "cores", "color", "colour", "colores", "colors", "colours", "farbe", "couleur", "colore",
        "marca", "brand", "marke", "marque", "modelo", "model", "modell", "modele", "modello",
        "tamanho", "size", "talla", "tamano",
    )

    private val EXPIRY_WORDS = setOf("validade", "vencimento", "caducidad", "vencimiento", "expiration", "expiry")
    private val OF_WORDS = setOf("do", "da", "dos", "das", "de", "del", "of", "on")
    private val ARTICLES = setOf("o", "a", "os", "as", "el", "la", "los", "las", "the")

    /** Someone's own or any one ("do meu passaporte", "de um ovo"): not the thing in hand. */
    private val NOT_A_HELD_THING = setOf(
        "meu", "minha", "meus", "minhas", "my", "mi", "mis", "seu", "sua", "seus", "suas", "your", "tu", "tus", "su", "sus",
        "nosso", "nossa", "our", "nuestro", "nuestra", "um", "uma", "uns", "umas", "un", "una", "an", "a",
    )

    /** Things whose expiry is a date to know, not a label to read. */
    private val DOCUMENT_WORDS = setOf(
        "passaporte", "documento", "documentos", "carteira", "cnh", "rg", "cpf", "identidade", "visto", "cartao", "contrato",
        "garantia", "assinatura", "plano", "seguro", "licenca", "habilitacao", "certificado", "certidao", "boleto", "fatura",
        "ipva", "iptu", "conta", "promocao", "cupom", "oferta", "vacina", "senha", "dominio", "mandato",
        "passport", "license", "licence", "visa", "card", "contract", "warranty", "subscription", "insurance", "certificate",
        "membership", "lease", "id", "password", "domain", "coupon", "offer",
        "pasaporte", "licencia", "carnet", "tarjeta", "contrato", "suscripcion", "dni", "cupon", "oferta",
    )

    /** "Qual a validade do pão?", "expiry date of the milk": the label of a thing named with a definite article. */
    private fun expiryOfThing(words: List<Word>): String? {
        val index = words.indexOfFirst { it.plain in EXPIRY_WORDS }
        if (index < 0) return null
        var i = index + 1
        if (words.getOrNull(i)?.plain == "date") i++
        if (words.getOrNull(i)?.plain !in OF_WORDS) return null
        i++
        if (words.getOrNull(i)?.plain in ARTICLES) i++
        val thing = words.getOrNull(i)?.plain ?: return null
        if (thing in NOT_A_HELD_THING || thing in DOCUMENT_WORDS) return null
        return "label-of-thing"
    }

    private val MY_WORDS = setOf(
        "meu", "minha", "meus", "minhas", "my", "mi", "mis", "mein", "meine", "meinen", "meinem", "meiner",
        "mon", "ma", "mio", "mia", "miei", "mie",
    )

    /** Words that may end a bare attribute question: "que cor é?", "what colour is it?". */
    private val ATTRIBUTE_FILLERS = setOf(
        "e", "eh", "es", "is", "it", "ist", "est", "c", "ce", "hat", "ha", "tem", "has", "have", "son", "are",
        "they", "sind", "sont", "sono", "das", "ca", "this", "that",
    )

    /**
     * Colour or brand of the user's own things ("what colour is my jacket", not "what's my favourite
     * colour"), or with nothing named after it ("que cor é?").
     */
    private fun attributeRule(words: List<Word>): String? {
        val first = words.indexOfFirst { it.plain in ATTRIBUTE_WORDS }
        if (first < 0) return null
        if (words.drop(first + 1).any { it.plain in MY_WORDS }) return "attribute-mine"
        val last = words.indexOfLast { it.plain in ATTRIBUTE_WORDS }
        return "attribute-bare".takeIf { words.drop(last + 1).all { it.plain in ATTRIBUTE_FILLERS } }
    }
}
