package com.fersaiyan.cyanbridge.plugins.walkingaid.ocr

import com.fersaiyan.cyanbridge.shared.platform.platformElapsedRealtimeMillis
import kotlin.concurrent.Volatile

/** The car the wearer waits for. Never logged, stored or sent. */
data class RideDetails(
    /** The ride app, or "" when the user entered the ride. */
    val app: String,
    val plate: String,
    /** Make and model as written, e.g. "Renault Duster". */
    val car: String? = null,
    /** The colour word as written ("prata", "white"). */
    val colorWord: String? = null,
    val color: CarColors.Family? = null,
    /** Car and colour in the text's own order and words ("silver Renault Duster", "Renault Duster prata"). */
    val description: String? = null,
) {
    /** Not the plate: this must be safe in a log line. */
    override fun toString() = "RideDetails(app=$app)"
}

/** The current ride, in memory only, from any source; forgotten [MAX_AGE_MS] after it was last given. */
class RideStore(private val clock: () -> Long = ::platformElapsedRealtimeMillis) {
    @Volatile private var ride: RideDetails? = null
    @Volatile private var seenAtMs = 0L

    /** Called with each new ride (another plate or car); a running Walking Aid session announces it. */
    @Volatile var listener: ((RideDetails) -> Unit)? = null

    fun offer(found: RideDetails) {
        val previous = current()
        ride = found
        seenAtMs = clock()
        if (previous?.plate != found.plate || previous.description != found.description) listener?.invoke(found)
    }

    fun current(): RideDetails? = ride?.takeIf { clock() - seenAtMs < MAX_AGE_MS }

    fun clear() {
        ride = null
    }

    companion object {
        /** Long enough for a dismissed "arriving soon" push; then the ride is over and bus signs are read again. */
        const val MAX_AGE_MS = 10 * 60_000L
    }
}

/** Matching what the reader sees on a car with the ride's plate. */
object RidePlateMatch {
    /** The Brazilian plate in [reads] (text and the recognizer's confidence), when there is one. */
    fun brazilian(reads: List<Pair<String, Float>>): Pair<String, Float>? =
        candidates(reads).map { OcrText.plateFormatFix(it.first) to it.second }
            .firstOrNull { it.first.length == 7 && OcrText.plateIn(it.first) != null }

    /** The read that shows [plate], or null. */
    fun find(reads: List<Pair<String, Float>>, plate: String): Pair<String, Float>? {
        val brazilian = brazilian(reads)
        return if (brazilian != null) {
            brazilian.takeIf { OcrText.plateMatches(it.first, plate) }
        } else {
            // Plates outside the Brazilian formats: a whole line or the whole read, exactly. A substring would accept
            // BAB1234 for BAB123.
            candidates(reads).takeIf { OcrText.plateIn(plate) == null }
                ?.firstOrNull { OcrText.normalize(it.first) == OcrText.normalize(plate) }
        }
    }

    /** A plate may be one line, two rows (motorcycles, old city band) or split by the detector. */
    private fun candidates(reads: List<Pair<String, Float>>) =
        reads + (reads.joinToString("") { it.first } to (reads.minOfOrNull { it.second } ?: 0f))

    /** "ABC1D23" -> "A B C 1 D 2 3", so speech reads characters, not a word. */
    fun spell(plate: String): String = plate.toCharArray().joinToString(" ")
}

/**
 * Plate, car and colour from a ride notification's texts (title, text, big text, lines), and from what the user enters.
 *
 * Formats verified from public screenshots (research 2026-12-03, ~/research/ride-notifications):
 * - Uber arrival push: "Christ is arriving soon in a Hyundai Elantra (7VSJ164). After arriving, …"; pt-BR
 *   "Saimon vai chegar em breve em um Chevrolet Onix (QFV3J75). Depois de 2 minutos, …" (no colour, plate in brackets);
 * - Uber "check your ride": "Check the license plate (FXC6172), car details (black Toyota Prius) and match …";
 * - Uber trip card: "3XFH2C • Silver Honda Civic".
 * 99's wording is not public yet. The car and colour are looked for only after an anchor ("in a", "em um", "en un",
 * "car details (", "•"), so a driver called Bianca or Mercedes is not taken for the colour or the make.
 */
object RideNotificationParser {
    private val PLATE_LABELED = Regex(
        "(?i)(?<!\\p{L})(?:placa|plate|license plate|licence plate|matr[ií]cula|patente|plaque|targa|kennzeichen)(?!\\p{L})[:\\s#(-]*([A-Z0-9]{1,4}[ -]?[A-Z0-9]{1,4}[ -]?[A-Z0-9]{0,3})(?![A-Z0-9])",
    )
    private val PLATE_IN_BRACKETS = Regex("\\(\\s*([A-Za-z0-9][A-Za-z0-9 -]{3,10}[A-Za-z0-9])\\s*\\)")
    private val PLATE_BEFORE_BULLET = Regex("(?:^|[•·]\\s*)([A-Z0-9][A-Z0-9 -]{3,9}[A-Z0-9])\\s*[•·]")
    /** Phrases that introduce the car; tried before the bullets, whose first part is often the driver's name. */
    private val PHRASE_ANCHORS = Regex(
        "(?i)(?<!\\p{L})(?:(?:in an?|em uma?|en una?|num|numa)(?!\\p{L})\\s*|(?:car details|detalhes do carro|datos del auto)\\s*\\(\\s*)",
    )
    private val BULLET_ANCHORS = Regex("[•·]\\s*")
    private val SCOPE_END = Regex("[•·()\\[\\].;,]|\\s-\\s")

    private fun plateLike(raw: String): String? =
        OcrText.normalize(raw).takeIf { it.length in 5..8 && it.any(Char::isDigit) && it.any(Char::isLetter) }

    fun parse(app: String, texts: List<String>): RideDetails? {
        val text = texts.filter { it.isNotBlank() }.joinToString(" • ")
        if (text.isBlank()) return null
        return details(app, text, plateIn(text) ?: return null)
    }

    /**
     * What the user typed, dictated or pasted about the ride ("ABC1D23 onix prata", or the ride app's own sentence): here
     * the whole text is about the car, so the plate and the car need no words around them. A plate must be in it.
     */
    fun parseTyped(text: String): RideDetails? {
        val line = text.replace(Regex("\\s+"), " ").trim()
        if (line.isEmpty()) return null
        parse("", listOf(line))?.takeIf { it.description != null }?.let { return it }
        val plate = plateIn(line) ?: line.split(' ', ',', ';').plus(line).firstNotNullOfOrNull { word ->
            plateLike(word.trim('.', ':', '(', ')'))?.takeIf { plate -> MODELS.none { OcrText.normalize(it) == plate } }
        } ?: return null
        // As typed: "onix prata", without the brand's capital.
        val named = MODELS.fold(line) { all, model -> all.replace(Regex("(?i)(?<![\\p{L}\\d])${Regex.escape(model)}(?![\\p{L}\\d])"), model) }
            .let { MAKES.fold(it) { all, make -> all.replace(Regex("(?i)(?<![\\p{L}\\d])${Regex.escape(make)}(?![\\p{L}\\d])"), make) } }
        // Without the plate, or "Honda Civic 3XFH2C" would read as the model.
        val car = named.replace(Regex("(?i)(?<![\\p{L}\\d])${plate.toCharArray().joinToString("[ -]?")}(?![\\p{L}\\d])"), " ")
        return details("", "• $car", plate)
    }

    /**
     * Texts another app or the user's automation handed over: a ride app's notification, or what the user wrote for it.
     * Only a plate that is known by its form or its wording counts: a discount code must not become a plate.
     */
    fun parseShared(texts: List<String>): RideDetails? {
        val ride = parse("", texts) ?: return null
        if (ride.description != null) return ride
        return texts.firstNotNullOfOrNull { text -> parseTyped(text)?.takeIf { it.plate == ride.plate && it.description != null } } ?: ride
    }

    /**
     * The lines of a picture of the ride app's screen. Only a plate that cannot be anything else counts (a clock or a
     * price must not become a plate); the car may be on any line.
     */
    fun parseScreen(lines: List<String>): RideDetails? {
        val text = lines.joinToString("\n")
        val plate = OcrText.plateIn(text) ?: labeledPlate(text) ?: return null
        return details("", lines.joinToString("") { " • $it" }, plate)
    }

    private fun labeledPlate(text: String): String? =
        PLATE_LABELED.find(text.uppercase())?.groupValues?.get(1)?.let { raw ->
            plateLike(raw) ?: plateLike(raw.substringBeforeLast(' ')) // "PLATE 7ABC123 AND": not the next word
        }

    private fun plateIn(text: String): String? = OcrText.plateIn(text)
            ?: labeledPlate(text)
            ?: PLATE_IN_BRACKETS.findAll(text).firstNotNullOfOrNull { plateLike(it.groupValues[1]) }
            ?: PLATE_BEFORE_BULLET.findAll(text).firstNotNullOfOrNull { plateLike(it.groupValues[1]) }

    private fun details(app: String, text: String, plate: String): RideDetails {
        // The phrases after each anchor, in order; the first that names a car (or else a colour) describes it.
        val scopes = (PHRASE_ANCHORS.findAll(text) + BULLET_ANCHORS.findAll(text)).map { m ->
            val rest = text.substring(m.range.last + 1)
            rest.substring(0, SCOPE_END.find(rest)?.range?.first ?: rest.length).trim()
        }.filter { it.isNotBlank() && OcrText.normalize(it) != plate }.toList()
        val scope = scopes.firstOrNull { carIn(it, CarColors.find(it)?.second) != null }
            ?: scopes.firstOrNull { CarColors.find(it) != null }
        val color = scope?.let(CarColors::find)
        val car = scope?.let { carIn(it, color?.second) }
        val description = when {
            car == null -> color?.second
            color == null -> car.first
            color.third < car.second -> "${color.second} ${car.first}"
            else -> "${car.first} ${color.second}"
        }
        return RideDetails(
            app = app, plate = plate, car = car?.first, colorWord = color?.second, color = color?.first,
            description = description,
        )
    }

    private val MAKES = listOf(
        "Chevrolet", "GM", "Fiat", "Volkswagen", "VW", "Hyundai", "Toyota", "Renault", "Ford", "Honda", "Nissan",
        "Jeep", "Peugeot", "Citroën", "Citroen", "Kia", "BYD", "Chery", "Caoa Chery", "Mitsubishi", "Suzuki",
        "Mercedes-Benz", "Mercedes", "BMW", "Audi", "Volvo", "Tesla", "Mazda", "Subaru", "Dodge", "RAM", "Lexus",
        "Skoda", "Seat", "Dacia", "Opel", "JAC", "GWM", "Haval",
    )
    private val MODELS = listOf(
        "Onix", "Prisma", "Cobalt", "Spin", "Tracker", "Cruze", "HB20", "HB20S", "Creta", "Kwid", "Sandero", "Logan",
        "Duster", "Mobi", "Argo", "Cronos", "Uno", "Palio", "Siena", "Strada", "Gol", "Voyage", "Polo", "Virtus",
        "T-Cross", "Nivus", "Corolla", "Etios", "Yaris", "Prius", "Camry", "Fiesta", "Civic", "HR-V", "Versa",
        "Kicks", "Sentra", "Renegade", "Compass", "Dolphin", "Model 3", "Model Y",
    ) // Not alone: models that are also everyday words (Up, Ka, Fit, City, Focus, Spin, Fox, Song, March); with a make they still work.
    private val SEPARATORS = Regex("[•·|,;()\\[\\]]")

    /** Make + model ("Renault Duster"), or a known model alone; with its start index in [text]. The earliest make wins. */
    private fun carIn(text: String, colorWord: String?): Pair<String, Int>? {
        // Case-sensitive (as brands are written, or all capitals): "Seat" must not match "seat".
        val make = MAKES.mapNotNull { make ->
            Regex("(?<![\\p{L}\\d])(?:${Regex.escape(make)}|${Regex.escape(make.uppercase())})(?![\\p{L}\\d])").find(text)
        }.minWithOrNull(compareBy<MatchResult> { it.range.first }.thenByDescending { it.value.length })
        if (make != null) {
            val m = make
            val rest = text.substring(m.range.last + 1).split(SEPARATORS).first().trim().split(Regex("\\s+"))
            val modelWords = rest.takeWhile { word ->
                word.isNotBlank() && !word.equals(colorWord, ignoreCase = true) && CarColors.find(word) == null &&
                    OcrText.plateIn(word) == null && (word.first().isUpperCase() || word.first().isDigit())
            }.take(2)
            val name = (listOf(text.substring(m.range)) + modelWords).joinToString(" ")
            return name to m.range.first
        }
        for (model in MODELS) {
            val m = Regex("(?<![\\p{L}\\d])(?:${Regex.escape(model)}|${Regex.escape(model.uppercase())})(?![\\p{L}\\d])").find(text) ?: continue
            return text.substring(m.range) to m.range.first
        }
        return null
    }
}
