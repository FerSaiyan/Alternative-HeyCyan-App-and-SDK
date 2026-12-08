package com.fersaiyan.cyanbridge.shared.weather

import com.fersaiyan.cyanbridge.shared.platform.HttpRequest
import com.fersaiyan.cyanbridge.shared.platform.HttpTransport
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.math.abs
import kotlin.math.roundToLong

// ── MET Norway Locationforecast 2.0 "compact" (https://api.met.no/weatherapi/locationforecast/2.0/documentation) ──

@Serializable
internal data class MetResponse(val properties: MetProperties = MetProperties())

@Serializable
internal data class MetProperties(val meta: MetMeta? = null, val timeseries: List<MetStep> = emptyList())

@Serializable
internal data class MetMeta(@SerialName("updated_at") val updatedAt: String? = null)

@Serializable
internal data class MetStep(val time: String, val data: MetData = MetData())

@Serializable
internal data class MetData(
    val instant: MetInstant? = null,
    @SerialName("next_1_hours") val next1Hours: MetPeriod? = null,
    @SerialName("next_6_hours") val next6Hours: MetPeriod? = null,
    @SerialName("next_12_hours") val next12Hours: MetPeriod? = null,
)

@Serializable
internal data class MetInstant(val details: MetInstantDetails? = null)

@Serializable
internal data class MetInstantDetails(
    @SerialName("air_temperature") val airTemperature: Double? = null,
    @SerialName("wind_speed") val windSpeed: Double? = null,
)

@Serializable
internal data class MetPeriod(val summary: MetSummary? = null, val details: MetPeriodDetails? = null)

@Serializable
internal data class MetSummary(@SerialName("symbol_code") val symbolCode: String? = null)

@Serializable
internal data class MetPeriodDetails(@SerialName("precipitation_amount") val precipitationAmount: Double? = null)

/** One forecast time: the temperature at [epochSeconds] and the hour (or six hours) after it. */
data class ForecastStep(
    val epochSeconds: Long,
    val temperature: Double?,
    val symbol1h: String?,
    val precipitation1h: Double?,
    val symbol6h: String?,
    val precipitation6h: Double?,
)

data class Forecast(val updatedAt: String?, val steps: List<ForecastStep>)

object MetNorwayParser {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** Throws on a body that is not a forecast. */
    fun parse(body: String): Forecast {
        val response = json.decodeFromString(MetResponse.serializer(), body)
        val steps = response.properties.timeseries.mapNotNull { step ->
            val at = WeatherTime.parseIso(step.time) ?: return@mapNotNull null
            ForecastStep(
                epochSeconds = at,
                temperature = step.data.instant?.details?.airTemperature,
                symbol1h = step.data.next1Hours?.summary?.symbolCode,
                precipitation1h = step.data.next1Hours?.details?.precipitationAmount,
                symbol6h = step.data.next6Hours?.summary?.symbolCode ?: step.data.next12Hours?.summary?.symbolCode,
                precipitation6h = step.data.next6Hours?.details?.precipitationAmount,
            )
        }.sortedBy { it.epochSeconds }
        require(steps.isNotEmpty()) { "The forecast has no time steps" }
        return Forecast(response.properties.meta?.updatedAt, steps)
    }
}

// ── Conditions ──

enum class Sky { CLEAR, FAIR, PARTLY_CLOUDY, CLOUDY, FOG }

enum class Precipitation { RAIN, SLEET, SNOW }

enum class Intensity { LIGHT, MODERATE, HEAVY }

/** A MET symbol_code ("lightrainshowers_day", "partlycloudy_night", "heavysnowandthunder") as sky or precipitation. */
data class WeatherCondition(
    val sky: Sky? = null,
    val precipitation: Precipitation? = null,
    val intensity: Intensity = Intensity.MODERATE,
    val showers: Boolean = false,
    val thunder: Boolean = false,
) {
    val wet: Boolean get() = precipitation != null

    companion object {
        fun fromSymbol(code: String?): WeatherCondition? {
            val base = code?.trim()?.lowercase()?.substringBefore('_')?.takeIf { it.isNotEmpty() } ?: return null
            when (base) {
                "clearsky" -> return WeatherCondition(sky = Sky.CLEAR)
                "fair" -> return WeatherCondition(sky = Sky.FAIR)
                "partlycloudy" -> return WeatherCondition(sky = Sky.PARTLY_CLOUDY)
                "cloudy" -> return WeatherCondition(sky = Sky.CLOUDY)
                "fog" -> return WeatherCondition(sky = Sky.FOG)
            }
            val intensity = when {
                base.startsWith("light") -> Intensity.LIGHT
                base.startsWith("heavy") -> Intensity.HEAVY
                else -> Intensity.MODERATE
            }
            val thunder = "thunder" in base
            val precipitation = when {
                "snow" in base -> Precipitation.SNOW
                "sleet" in base -> Precipitation.SLEET
                "rain" in base || thunder -> Precipitation.RAIN
                else -> return null
            }
            return WeatherCondition(precipitation = precipitation, intensity = intensity, showers = "showers" in base, thunder = thunder)
        }
    }
}

// ── What the answer says ──

data class WeatherNow(val temperature: Int?, val condition: WeatherCondition?, val precipitating: Boolean)

/**
 * One local day (today from the current hour on, or all of tomorrow). [firstWetHour] is the local hour the first
 * precipitation is expected; [condition] is the precipitation when [wet], otherwise the most common sky.
 */
data class DaySummary(
    val minTemperature: Int?,
    val maxTemperature: Int?,
    val condition: WeatherCondition?,
    val precipitationMm: Double,
    val wet: Boolean,
    val firstWetHour: Int?,
)

data class WeatherReport(val now: WeatherNow?, val today: DaySummary?, val tomorrow: DaySummary?, val currentHour: Int)

object WeatherSummarizer {
    /** A day counts as wet from this much precipitation (mm). */
    const val WET_DAY_MM = 0.4
    private const val WET_HOUR_MM = 0.1
    private const val WET_SIX_HOURS_MM = 0.3

    /** [utcOffsetSeconds]: the phone's offset from UTC now (local days and hours). */
    fun report(forecast: Forecast, nowEpochSeconds: Long, utcOffsetSeconds: Int): WeatherReport {
        fun localDay(epoch: Long) = (epoch + utcOffsetSeconds).floorDiv(86_400L)
        fun localHour(epoch: Long) = ((epoch + utcOffsetSeconds).mod(86_400L) / 3_600L).toInt()
        val today = localDay(nowEpochSeconds)
        // The step whose hour holds "now", then later ones.
        val upcoming = forecast.steps.filter { it.epochSeconds + 3_600L > nowEpochSeconds }
        val current = upcoming.firstOrNull()
        val now = current?.let { step ->
            val condition = WeatherCondition.fromSymbol(step.symbol1h ?: step.symbol6h)
            WeatherNow(
                temperature = step.temperature?.let(::roundTemperature),
                condition = condition,
                precipitating = condition?.wet == true && (step.precipitation1h ?: 0.0) >= WET_HOUR_MM,
            )
        }
        fun day(steps: List<ForecastStep>): DaySummary? {
            if (steps.isEmpty()) return null
            val temperatures = steps.mapNotNull { it.temperature }
            var total = 0.0
            var firstWet: Int? = null
            val wetConditions = mutableListOf<WeatherCondition>()
            steps.forEach { step ->
                val hourly = step.precipitation1h
                val amount = hourly ?: step.precipitation6h ?: 0.0
                total += amount
                val symbol = if (hourly != null) step.symbol1h else step.symbol6h
                val condition = WeatherCondition.fromSymbol(symbol)
                val wetStep = amount >= (if (hourly != null) WET_HOUR_MM else WET_SIX_HOURS_MM)
                if (wetStep) {
                    if (firstWet == null) firstWet = localHour(step.epochSeconds)
                    condition?.takeIf { it.wet }?.let(wetConditions::add)
                }
            }
            val wet = total >= WET_DAY_MM
            val condition = if (wet) wetCondition(wetConditions, total) else skyCondition(steps, ::localHour)
            return DaySummary(
                minTemperature = temperatures.minOrNull()?.let(::roundTemperature),
                maxTemperature = temperatures.maxOrNull()?.let(::roundTemperature),
                condition = condition,
                precipitationMm = total,
                wet = wet,
                firstWetHour = if (wet) firstWet else null,
            )
        }
        return WeatherReport(
            now = now,
            today = day(upcoming.filter { localDay(it.epochSeconds) == today }),
            tomorrow = day(forecast.steps.filter { localDay(it.epochSeconds) == today + 1 }),
            currentHour = localHour(nowEpochSeconds),
        )
    }

    private fun roundTemperature(value: Double): Int = kotlin.math.round(value).toInt()

    /** The most common kind of precipitation; intensity from the day's total, thunder when any hour has it. */
    private fun wetCondition(conditions: List<WeatherCondition>, totalMm: Double): WeatherCondition {
        val kind = conditions.mapNotNull { it.precipitation }.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key ?: Precipitation.RAIN
        val intensity = when {
            totalMm < 2.0 -> Intensity.LIGHT
            totalMm < 12.0 -> Intensity.MODERATE
            else -> Intensity.HEAVY
        }
        val showers = conditions.count { it.showers } * 2 > conditions.size
        return WeatherCondition(precipitation = kind, intensity = intensity, showers = showers, thunder = conditions.any { it.thunder })
    }

    /** The most common sky in daytime (7–19 h) when there is any, otherwise over the whole day. */
    private fun skyCondition(steps: List<ForecastStep>, localHour: (Long) -> Int): WeatherCondition? {
        val skies = steps.map { step -> localHour(step.epochSeconds) to WeatherCondition.fromSymbol(step.symbol1h ?: step.symbol6h) }
            .mapNotNull { (hour, condition) -> condition?.let { hour to (it.sky ?: Sky.CLOUDY) } }
        val daytime = skies.filter { (hour, _) -> hour in 7..19 }.ifEmpty { skies }
        return daytime.groupingBy { it.second }.eachCount().maxByOrNull { it.value }?.key?.let { WeatherCondition(sky = it) }
    }
}

// ── Time parsing (UTC ISO 8601 and HTTP dates), no platform calendar needed ──

object WeatherTime {
    /** "2026-11-25T12:00:00Z" → epoch seconds. */
    fun parseIso(text: String): Long? {
        val match = ISO.matchEntire(text.trim()) ?: return null
        val (y, mo, d, h, mi, s) = match.destructured
        return epochSeconds(y.toInt(), mo.toInt(), d.toInt(), h.toInt(), mi.toInt(), s.toInt())
    }

    /** "Wed, 25 Nov 2026 20:41:25 GMT" (RFC 1123, as in Expires / Last-Modified) → epoch seconds. */
    fun parseHttpDate(text: String?): Long? {
        val match = HTTP_DATE.find(text?.trim().orEmpty()) ?: return null
        val (d, monthName, y, h, mi, s) = match.destructured
        val month = MONTHS.indexOf(monthName.lowercase()) + 1
        if (month == 0) return null
        return epochSeconds(y.toInt(), month, d.toInt(), h.toInt(), mi.toInt(), s.toInt())
    }

    fun epochSeconds(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int): Long =
        daysFromCivil(year, month, day) * 86_400L + hour * 3_600L + minute * 60L + second

    /** Days since 1970-01-01 (Howard Hinnant's days_from_civil). */
    private fun daysFromCivil(year: Int, month: Int, day: Int): Long {
        val y = (if (month <= 2) year - 1 else year).toLong()
        val era = y.floorDiv(400L)
        val yoe = y - era * 400
        val mp = (month + 9) % 12
        val doy = (153 * mp + 2) / 5 + day - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146_097L + doe - 719_468L
    }

    private val ISO = Regex("""(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2}):(\d{2})(?:\.\d+)?Z""")
    private val HTTP_DATE = Regex("""(\d{1,2}) ([A-Za-z]{3}) (\d{4}) (\d{2}):(\d{2}):(\d{2}) GMT""")
    private val MONTHS = listOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")
}

// ── The API client ──

/**
 * MET Norway Locationforecast 2.0 compact, by its terms of service (https://api.met.no/doc/TermsOfService): an
 * identifying User-Agent, coordinates with at most 4 decimals (2 here: about 1 km, more private and cache-friendly), the
 * response kept until its Expires time and then revalidated with If-Modified-Since, no requests while a 403/429 asks to
 * slow down. Data: CC BY 4.0, credit "MET Norway" ([ATTRIBUTION]).
 */
class MetNorwayClient(
    private val transport: HttpTransport,
    private val clockMillis: () -> Long,
    private val log: (String) -> Unit = {},
    private val userAgent: String = USER_AGENT,
) {
    private class Cached(val key: Pair<Long, Long>, val forecast: Forecast, val expiresAtMs: Long, val lastModified: String?, val fetchedAtMs: Long)

    private var cached: Cached? = null
    private var pausedUntilMs = 0L

    /** Requests sent (tests and logs). */
    var requestCount: Int = 0
        private set

    suspend fun forecast(latitude: Double, longitude: Double): Result<Forecast> {
        val key = hundredths(latitude) to hundredths(longitude)
        val now = clockMillis()
        val previous = cached?.takeIf { it.key == key }
        if (previous != null && now < previous.expiresAtMs) {
            log("MET Norway: cached forecast for ${place(key)} (expires in ${(previous.expiresAtMs - now) / 1000} s)")
            return Result.success(previous.forecast)
        }
        if (now < pausedUntilMs) {
            log("MET Norway: paused after a 403/429 for ${(pausedUntilMs - now) / 1000} s more")
            return stale(previous, now, "requests paused")
        }
        val headers = buildMap {
            put("User-Agent", userAgent)
            put("Accept", "application/json")
            previous?.lastModified?.let { put("If-Modified-Since", it) }
        }
        val url = url(key)
        requestCount++
        val response = try {
            transport.execute(HttpRequest("GET", url, headers, connectTimeoutMs = 8_000, readTimeoutMs = 8_000))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            log("MET Norway: request failed: ${failure.message}")
            return stale(previous, now, failure.message ?: "network error")
        }
        val expires = WeatherTime.parseHttpDate(header(response.headers, "Expires"))?.times(1000)
            ?.takeIf { it > now } ?: (now + DEFAULT_TTL_MS)
        return when (response.statusCode) {
            200, 203 -> runCatching { MetNorwayParser.parse(response.body) }.fold(
                onSuccess = { forecast ->
                    cached = Cached(key, forecast, expires, header(response.headers, "Last-Modified"), now)
                    log("MET Norway: ${response.statusCode} for ${place(key)}, ${forecast.steps.size} steps, updated ${forecast.updatedAt}, expires in ${(expires - now) / 1000} s")
                    Result.success(forecast)
                },
                onFailure = { error ->
                    log("MET Norway: unreadable forecast: ${error.message}")
                    stale(previous, now, "unreadable forecast")
                },
            )
            304 -> if (previous != null) {
                cached = Cached(key, previous.forecast, expires, header(response.headers, "Last-Modified") ?: previous.lastModified, now)
                log("MET Norway: 304 not modified for ${place(key)}, kept for ${(expires - now) / 1000} s more")
                Result.success(previous.forecast)
            } else {
                Result.failure(IllegalStateException("304 without a cached forecast"))
            }
            403, 429 -> {
                pausedUntilMs = now + PAUSE_MS
                log("MET Norway: HTTP ${response.statusCode}; pausing requests for ${PAUSE_MS / 60_000} min")
                stale(previous, now, "HTTP ${response.statusCode}")
            }
            else -> {
                log("MET Norway: HTTP ${response.statusCode}")
                stale(previous, now, "HTTP ${response.statusCode}")
            }
        }
    }

    /** An expired forecast for the same place, while it is not too old; otherwise the failure. */
    private fun stale(previous: Cached?, now: Long, why: String): Result<Forecast> =
        if (previous != null && now - previous.fetchedAtMs < STALE_MAX_MS) {
            log("MET Norway: using the forecast from ${(now - previous.fetchedAtMs) / 60_000} min ago ($why)")
            Result.success(previous.forecast)
        } else {
            Result.failure(IllegalStateException(why))
        }

    private fun header(headers: Map<String, List<String>>, name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()?.takeIf { it.isNotBlank() }

    companion object {
        const val USER_AGENT = "CyanBridge/2.5.1 https://cyanbridgelabs.com"
        const val BASE_URL = "https://api.met.no/weatherapi/locationforecast/2.0/compact"
        const val ATTRIBUTION = "Weather data: MET Norway (CC BY 4.0)"
        const val DEFAULT_TTL_MS = 30 * 60_000L
        const val STALE_MAX_MS = 3 * 60 * 60_000L
        const val PAUSE_MS = 10 * 60_000L

        /** Coordinates rounded to 2 decimals (about 1 km). */
        fun hundredths(value: Double): Long = (value * 100).roundToLong()

        fun formatHundredths(value: Long): String {
            val sign = if (value < 0) "-" else ""
            val magnitude = abs(value)
            return "$sign${magnitude / 100}.${(magnitude % 100).toString().padStart(2, '0')}"
        }

        fun url(latitude: Double, longitude: Double): String = url(hundredths(latitude) to hundredths(longitude))

        private fun url(key: Pair<Long, Long>) = "$BASE_URL?lat=${formatHundredths(key.first)}&lon=${formatHundredths(key.second)}"

        private fun place(key: Pair<Long, Long>) = "${formatHundredths(key.first)},${formatHundredths(key.second)}"
    }
}
