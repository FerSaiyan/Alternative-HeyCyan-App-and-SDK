package com.fersaiyan.cyanbridge.plugins.walkingaid.ocr

import android.os.SystemClock
import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidTestHooks

/**
 * The ride the wearer is waiting for, taken from the ride app's own notification ("Ricardo is arriving in a silver
 * Renault Duster • AYO9034"), so Walking Aid's ride mode can check cars without being told: the plate is matched by
 * the reader, the car and colour are spoken and the colour ranks cars when several are in view. Read on the phone,
 * kept in memory only (never logged, stored or sent), and forgotten after [MAX_AGE_MS]. Needs notification access
 * (Walking Aid settings asks for it; NotificationForwarderService delivers the notifications).
 */
object RideNotificationPlate {
    data class Ride(
        val app: String,
        val plate: String,
        /** Make and model as written, e.g. "Renault Duster". */
        val car: String? = null,
        /** The colour word as written ("prata", "white"). */
        val colorWord: String? = null,
        val color: CarColors.Family? = null,
        /** Car and colour in the notification's own order and words ("silver Renault Duster", "Renault Duster prata"). */
        val description: String? = null,
    )

    /** Ride-hailing apps whose notifications carry the driver's car (package -> name). */
    val RIDE_APPS = mapOf(
        "com.ubercab" to "Uber",
        "com.ubercab.uberlite" to "Uber",
        "com.taxis99" to "99",
        "br.com.easytaxi" to "99",
        "com.cabify.rider" to "Cabify",
        "sinet.startup.inDriver" to "inDrive",
        "com.indriver" to "inDrive",
        "me.lyft.android" to "Lyft",
        "ee.mtakso.client" to "Bolt",
        "com.didiglobal.passenger" to "DiDi",
    )
    private const val MAX_AGE_MS = 60 * 60_000L

    @Volatile private var ride: Ride? = null
    @Volatile private var seenAtMs = 0L

    /** Called with each newly seen ride (a new plate); Walking Aid announces it while a session waits for a ride. */
    @Volatile var listener: ((Ride) -> Unit)? = null

    fun isRideApp(packageName: String): Boolean = packageName in RIDE_APPS || packageName in WalkingAidTestHooks.extraRidePackages

    fun onNotification(packageName: String, vararg texts: String?) {
        if (!isRideApp(packageName)) return
        val found = RideNotificationParser.parse(RIDE_APPS[packageName] ?: packageName, texts.filterNotNull()) ?: return
        val previous = current()
        ride = found
        seenAtMs = SystemClock.elapsedRealtime()
        WalkingAidTestHooks.emit("ride", "plate=${found.plate} car=${found.car} color=${found.color} description=${found.description}")
        if (previous?.plate != found.plate || previous.description != found.description) listener?.invoke(found)
    }

    fun current(): Ride? = ride?.takeIf { SystemClock.elapsedRealtime() - seenAtMs < MAX_AGE_MS }

    fun clear() {
        ride = null
    }
}

/**
 * Plate, car and colour from a ride notification's texts (title, text, big text, lines). Pure, for unit tests.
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

    fun parse(app: String, texts: List<String>): RideNotificationPlate.Ride? {
        val text = texts.filter { it.isNotBlank() }.joinToString(" • ")
        if (text.isBlank()) return null
        val plate = WalkingAidGoalParser.plateIn(text)
            ?: PLATE_LABELED.find(text.uppercase())?.groupValues?.get(1)?.let { raw ->
                plateLike(raw) ?: plateLike(raw.substringBeforeLast(' ')) // "PLATE 7ABC123 AND": not the next word
            }
            ?: PLATE_IN_BRACKETS.findAll(text).firstNotNullOfOrNull { plateLike(it.groupValues[1]) }
            ?: PLATE_BEFORE_BULLET.findAll(text).firstNotNullOfOrNull { plateLike(it.groupValues[1]) }
            ?: return null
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
        return RideNotificationPlate.Ride(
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
                    WalkingAidGoalParser.plateIn(word) == null && (word.first().isUpperCase() || word.first().isDigit())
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
