package com.fersaiyan.cyanbridge.shared.weather

import com.fersaiyan.cyanbridge.shared.assistant.DeviceLocation
import com.fersaiyan.cyanbridge.shared.assistant.LocalIntent
import com.fersaiyan.cyanbridge.shared.assistant.WeatherAnswers
import com.fersaiyan.cyanbridge.shared.assistant.WeatherDay
import com.fersaiyan.cyanbridge.shared.assistant.WeatherFocus
import com.fersaiyan.cyanbridge.shared.platform.HttpRequest
import com.fersaiyan.cyanbridge.shared.platform.HttpResponse
import com.fersaiyan.cyanbridge.shared.platform.HttpTransport
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * MET Norway Locationforecast 2.0 compact: parsing, the day summaries, the spoken sentences and the client's caching
 * rules. The sample is written by hand from the documented schema (no live calls in tests).
 */
class MetNorwayTest {
    /** São Paulo-like place, UTC−3; "now" is 2026-11-25 12:30 UTC = 09:30 local (a Wednesday). */
    private val offset = -3 * 3600
    private val now = WeatherTime.epochSeconds(2026, 11, 25, 12, 30, 0)

    private fun hourly(time: String, temperature: Double, symbol: String, mm: Double) = """
        {"time":"$time","data":{"instant":{"details":{"air_pressure_at_sea_level":1013.2,"air_temperature":$temperature,
        "cloud_area_fraction":80.5,"relative_humidity":71.0,"wind_from_direction":120.3,"wind_speed":2.4}},
        "next_12_hours":{"summary":{"symbol_code":"$symbol"},"details":{}},
        "next_1_hours":{"summary":{"symbol_code":"$symbol"},"details":{"precipitation_amount":$mm}},
        "next_6_hours":{"summary":{"symbol_code":"$symbol"},"details":{"precipitation_amount":$mm}}}}
    """.trimIndent()

    private fun sixHourly(time: String, temperature: Double, symbol: String, mm: Double) = """
        {"time":"$time","data":{"instant":{"details":{"air_temperature":$temperature,"wind_speed":3.1}},
        "next_12_hours":{"summary":{"symbol_code":"$symbol"},"details":{}},
        "next_6_hours":{"summary":{"symbol_code":"$symbol"},"details":{"precipitation_amount":$mm}}}}
    """.trimIndent()

    private val sample = """
        {"type":"Feature","geometry":{"type":"Point","coordinates":[-46.63,-23.55,760]},
         "properties":{"meta":{"updated_at":"2026-11-25T11:02:41Z","units":{"air_pressure_at_sea_level":"hPa",
           "air_temperature":"celsius","cloud_area_fraction":"%","precipitation_amount":"mm","relative_humidity":"%",
           "wind_from_direction":"degrees","wind_speed":"m/s"}},
          "timeseries":[
            ${hourly("2026-11-25T12:00:00Z", 21.4, "partlycloudy_day", 0.0)},
            ${hourly("2026-11-25T13:00:00Z", 22.6, "fair_day", 0.0)},
            ${hourly("2026-11-25T15:00:00Z", 25.2, "cloudy", 0.0)},
            ${hourly("2026-11-25T18:00:00Z", 26.8, "lightrain", 0.6)},
            ${hourly("2026-11-25T19:00:00Z", 24.9, "rain", 2.1)},
            ${hourly("2026-11-25T21:00:00Z", 22.0, "lightrain", 0.3)},
            ${hourly("2026-11-26T00:00:00Z", 19.6, "cloudy", 0.0)},
            ${hourly("2026-11-26T03:00:00Z", 18.2, "cloudy", 0.0)},
            ${sixHourly("2026-11-26T06:00:00Z", 17.5, "cloudy", 0.0)},
            ${sixHourly("2026-11-26T12:00:00Z", 20.1, "rainshowers_day", 3.4)},
            ${sixHourly("2026-11-26T18:00:00Z", 23.0, "heavyrainandthunder", 8.2)},
            ${sixHourly("2026-11-27T00:00:00Z", 19.0, "partlycloudy_night", 0.0)},
            {"time":"2026-11-27T06:00:00Z","data":{"instant":{"details":{"air_temperature":16.0}}}}
          ]}}
    """.trimIndent()

    private val report by lazy { WeatherSummarizer.report(MetNorwayParser.parse(sample), now, offset) }

    @Test
    fun theSampleParses() {
        val forecast = MetNorwayParser.parse(sample)
        assertEquals("2026-11-25T11:02:41Z", forecast.updatedAt)
        assertEquals(13, forecast.steps.size)
        assertEquals(WeatherTime.epochSeconds(2026, 11, 25, 12, 0, 0), forecast.steps.first().epochSeconds)
        assertEquals("partlycloudy_day", forecast.steps.first().symbol1h)
        assertNull(forecast.steps[8].precipitation1h)
        assertEquals(3.4, forecast.steps[9].precipitation6h)
    }

    @Test
    fun timesParse() {
        assertEquals(0L, WeatherTime.parseIso("1970-01-01T00:00:00Z"))
        assertEquals(951_868_800L, WeatherTime.parseIso("2000-03-01T00:00:00Z"))
        assertEquals(WeatherTime.epochSeconds(2026, 11, 25, 20, 41, 25), WeatherTime.parseHttpDate("Wed, 25 Nov 2026 20:41:25 GMT"))
        assertNull(WeatherTime.parseHttpDate("soon"))
    }

    @Test
    fun symbolsBecomeConditions() {
        assertEquals(WeatherCondition(sky = Sky.PARTLY_CLOUDY), WeatherCondition.fromSymbol("partlycloudy_night"))
        assertEquals(
            WeatherCondition(precipitation = Precipitation.RAIN, intensity = Intensity.LIGHT, showers = true),
            WeatherCondition.fromSymbol("lightrainshowers_day"),
        )
        assertEquals(
            WeatherCondition(precipitation = Precipitation.SNOW, intensity = Intensity.HEAVY, thunder = true),
            WeatherCondition.fromSymbol("heavysnowandthunder"),
        )
        assertEquals(Precipitation.SLEET, WeatherCondition.fromSymbol("sleetshowers_polartwilight")?.precipitation)
        assertNull(WeatherCondition.fromSymbol(null))
    }

    @Test
    fun theReportSummarisesNowTodayAndTomorrowInLocalTime() {
        assertEquals(9, report.currentHour)
        assertEquals(WeatherNow(21, WeatherCondition(sky = Sky.PARTLY_CLOUDY), precipitating = false), report.now)
        val today = report.today!!
        assertEquals(20, today.minTemperature)
        assertEquals(27, today.maxTemperature)
        assertTrue(today.wet)
        assertEquals(15, today.firstWetHour)
        assertEquals(WeatherCondition(precipitation = Precipitation.RAIN, intensity = Intensity.MODERATE), today.condition)
        val tomorrow = report.tomorrow!!
        assertEquals(18, tomorrow.minTemperature)
        assertEquals(23, tomorrow.maxTemperature)
        assertEquals(9, tomorrow.firstWetHour)
        assertEquals(11.6, tomorrow.precipitationMm, 0.001)
        assertTrue(tomorrow.condition!!.thunder)
    }

    @Test
    fun portugueseSentences() {
        fun pt(day: WeatherDay, focus: WeatherFocus) = WeatherSentences.answer(report, day, focus, "pt-BR")
        assertEquals(
            "Agora faz 21 graus, com céu parcialmente nublado. Hoje, máxima de 27 e mínima de 20 graus, com chuva a partir das 15 horas.",
            pt(WeatherDay.TODAY, WeatherFocus.GENERAL),
        )
        assertEquals("Sim, há previsão de chuva hoje a partir das 15 horas, cerca de 3 milímetros.", pt(WeatherDay.TODAY, WeatherFocus.RAIN))
        assertEquals("Não, agora não está chovendo. Mas há previsão de chuva a partir das 15 horas.", pt(WeatherDay.NOW, WeatherFocus.RAIN))
        assertEquals("Sim, leve guarda-chuva: há previsão de chuva hoje a partir das 15 horas.", pt(WeatherDay.TODAY, WeatherFocus.UMBRELLA))
        assertEquals(
            "Amanhã, máxima de 23 e mínima de 18 graus, com chuva e trovoadas a partir das 9 horas, cerca de 12 milímetros.",
            pt(WeatherDay.TOMORROW, WeatherFocus.GENERAL),
        )
        assertEquals("Agora faz 21 graus. Hoje, máxima de 27 e mínima de 20 graus.", pt(WeatherDay.NOW, WeatherFocus.TEMPERATURE))
    }

    @Test
    fun englishAndSpanishSentences() {
        assertEquals(
            "It's 21 degrees now, with partly cloudy skies. Today, a high of 27 and a low of 20 degrees, with rain from 3 PM.",
            WeatherSentences.answer(report, WeatherDay.TODAY, WeatherFocus.GENERAL, "en-US"),
        )
        assertEquals(
            "Yes, expect rain and thunderstorms tomorrow from 9 AM, about 12 millimeters.",
            WeatherSentences.answer(report, WeatherDay.TOMORROW, WeatherFocus.RAIN, "en"),
        )
        assertEquals(
            "Sí, se espera lluvia y tormentas mañana a partir de las 9 horas, unos 12 milímetros.",
            WeatherSentences.answer(report, WeatherDay.TOMORROW, WeatherFocus.RAIN, "es-ES"),
        )
        assertEquals(
            "Ahora hace 21 grados, con cielo parcialmente nublado. Hoy, máxima de 27 y mínima de 20 grados, con lluvia a partir de las 15 horas.",
            WeatherSentences.answer(report, WeatherDay.TODAY, WeatherFocus.GENERAL, "es"),
        )
    }

    @Test
    fun aDryColdDay() {
        val start = WeatherTime.epochSeconds(2026, 7, 10, 10, 0, 0)
        val forecast = Forecast(
            null,
            (0 until 10).map { hour ->
                ForecastStep(start + hour * 3600L, temperature = -1.6 + hour * 0.4, symbol1h = "clearsky_day", precipitation1h = 0.0, symbol6h = "clearsky_day", precipitation6h = 0.0)
            },
        )
        val dry = WeatherSummarizer.report(forecast, start + 600, 0)
        assertEquals("Não, não há chuva prevista para hoje.", WeatherSentences.answer(dry, WeatherDay.TODAY, WeatherFocus.RAIN, "pt"))
        assertEquals("No need: no rain is expected today.", WeatherSentences.answer(dry, WeatherDay.TODAY, WeatherFocus.UMBRELLA, "en"))
        assertEquals(
            "Agora faz menos 2 graus, com céu limpo. Hoje, máxima de 2 e mínima de menos 2 graus, sem chuva prevista.",
            WeatherSentences.answer(dry, WeatherDay.TODAY, WeatherFocus.GENERAL, "pt"),
        )
        // Nothing for tomorrow in this forecast.
        assertEquals("Não encontrei a previsão para esse período.", WeatherSentences.answer(dry, WeatherDay.TOMORROW, WeatherFocus.GENERAL, "pt"))
    }

    // ── The client ──

    private class FakeTransport(var respond: (HttpRequest) -> HttpResponse) : HttpTransport {
        val requests = mutableListOf<HttpRequest>()

        override suspend fun execute(request: HttpRequest): HttpResponse {
            requests += request
            return respond(request)
        }
    }

    private fun httpDate(epochSeconds: Long): String {
        // Only the dates the tests use (25 Nov 2026).
        val secondsOfDay = epochSeconds - WeatherTime.epochSeconds(2026, 11, 25, 0, 0, 0)
        val h = secondsOfDay / 3600
        val m = secondsOfDay % 3600 / 60
        return "Wed, 25 Nov 2026 ${h.toString().padStart(2, '0')}:${m.toString().padStart(2, '0')}:00 GMT"
    }

    @Test
    fun theClientIdentifiesItselfRoundsCoordinatesAndObeysExpires() = runTest {
        var clock = now * 1000
        val transport = FakeTransport {
            HttpResponse(200, mapOf("Expires" to listOf(httpDate(now + 1800)), "Last-Modified" to listOf("Wed, 25 Nov 2026 11:02:41 GMT")), sample)
        }
        val client = MetNorwayClient(transport, { clock })

        assertTrue(client.forecast(-23.550520, -46.633308).isSuccess)
        val first = transport.requests.single()
        assertEquals("https://api.met.no/weatherapi/locationforecast/2.0/compact?lat=-23.55&lon=-46.63", first.url)
        assertEquals("CyanBridge/2.5.1 https://cyanbridgelabs.com", first.headers["User-Agent"])
        assertNull(first.headers["If-Modified-Since"])

        // Before Expires (and for the same ~1 km place): no new request.
        clock += 10 * 60_000L
        assertTrue(client.forecast(-23.5549, -46.6302).isSuccess)
        assertEquals(1, transport.requests.size)

        // After Expires: revalidated with If-Modified-Since; a 304 keeps the cached forecast.
        clock += 25 * 60_000L
        transport.respond = { HttpResponse(304, mapOf("Expires" to listOf(httpDate(now + 3600 + 1800))), "") }
        assertEquals(13, client.forecast(-23.55, -46.63).getOrThrow().steps.size)
        assertEquals(2, transport.requests.size)
        assertEquals("Wed, 25 Nov 2026 11:02:41 GMT", transport.requests[1].headers["If-Modified-Since"])

        // Another place is another request.
        transport.respond = { HttpResponse(200, emptyMap(), sample) }
        assertTrue(client.forecast(38.7223, -9.1393).isSuccess)
        assertEquals("https://api.met.no/weatherapi/locationforecast/2.0/compact?lat=38.72&lon=-9.14", transport.requests[2].url)
    }

    @Test
    fun throttlingPausesRequestsAndAnOldForecastIsUsedMeanwhile() = runTest {
        var clock = now * 1000
        val transport = FakeTransport { HttpResponse(200, emptyMap(), sample) }
        val client = MetNorwayClient(transport, { clock })
        assertTrue(client.forecast(-23.55, -46.63).isSuccess)

        clock += MetNorwayClient.DEFAULT_TTL_MS + 1
        transport.respond = { HttpResponse(429, emptyMap(), "Too Many Requests") }
        assertTrue(client.forecast(-23.55, -46.63).isSuccess, "the forecast from 30 min ago is still fine")
        assertEquals(2, transport.requests.size)

        clock += 60_000L
        assertTrue(client.forecast(-23.55, -46.63).isSuccess)
        assertEquals(2, transport.requests.size, "no request while paused")

        // A place never fetched fails while paused.
        assertTrue(client.forecast(10.0, 10.0).isFailure)
        assertEquals(2, transport.requests.size)
    }

    @Test
    fun weatherAnswersSaySoWhenLocationIsMissingAndCreditMetNorway() = runTest {
        val client = MetNorwayClient(FakeTransport { HttpResponse(200, emptyMap(), sample) }, { now * 1000 })
        fun answers(location: DeviceLocation) = WeatherAnswers(client, { location }, { now * 1000 }, { offset })
        val rain = LocalIntent.Weather(WeatherDay.TODAY, WeatherFocus.RAIN, "pt")

        val answer = answers(DeviceLocation.Fix(-23.55, -46.63, 0, "fresh")).answer(rain, "pt-BR")
        assertEquals("Sim, há previsão de chuva hoje a partir das 15 horas, cerca de 3 milímetros.", answer.spoken)
        assertEquals(answer.spoken + "\n\nWeather data: MET Norway (CC BY 4.0)", answer.chatText)

        assertTrue(answers(DeviceLocation.Denied).answer(rain, "pt").spoken.contains("Ajustes"))
        assertTrue(answers(DeviceLocation.NeedsApp).answer(rain, "en").spoken.startsWith("To get the weather I need your location"))
        assertTrue(answers(DeviceLocation.Unavailable).answer(rain, "es").spoken.startsWith("No pude obtener tu ubicación"))

        val failing = WeatherAnswers(MetNorwayClient(FakeTransport { HttpResponse(500, emptyMap(), "") }, { now * 1000 }), { DeviceLocation.Fix(1.0, 1.0, 0, "fresh") }, { now * 1000 }, { offset })
        assertEquals("Não consegui obter a previsão do tempo agora.", failing.answer(rain, "pt").spoken)
    }
}
