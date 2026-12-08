package com.fersaiyan.cyanbridge.shared.weather

import com.fersaiyan.cyanbridge.shared.assistant.WeatherDay
import com.fersaiyan.cyanbridge.shared.assistant.WeatherFocus
import kotlin.math.roundToInt

/**
 * The spoken weather answer, one or two short sentences in pt, en or es (other languages get English), built from a
 * [WeatherReport] without a model. Hours are 24 h in pt/es ("a partir das 15 horas") and 12 h in en ("from 3 PM").
 */
object WeatherSentences {
    val LANGUAGES = setOf("pt", "en", "es")

    fun answer(report: WeatherReport, day: WeatherDay, focus: WeatherFocus, languageTag: String): String {
        val t = texts(languageTag)
        val today = report.today
        val tomorrow = report.tomorrow
        val now = report.now
        return when (focus) {
            WeatherFocus.RAIN, WeatherFocus.UMBRELLA -> when (day) {
                WeatherDay.TOMORROW -> tomorrow?.let { t.rainOn(it, tomorrow = true, umbrella = focus == WeatherFocus.UMBRELLA) }
                WeatherDay.NOW -> if (focus == WeatherFocus.RAIN) t.rainNow(now, today, report.currentHour) else today?.let { t.rainOn(it, false, true) }
                WeatherDay.TODAY -> today?.let { t.rainOn(it, tomorrow = false, umbrella = focus == WeatherFocus.UMBRELLA) }
            }
            WeatherFocus.TEMPERATURE, WeatherFocus.GENERAL -> when (day) {
                WeatherDay.TOMORROW -> tomorrow?.let { t.tomorrow(it, withCondition = focus == WeatherFocus.GENERAL) }
                else -> listOfNotNull(
                    now?.let { t.now(it, withCondition = focus == WeatherFocus.GENERAL) },
                    today?.let { t.todayRange(it, report.currentHour, withRain = focus == WeatherFocus.GENERAL) },
                ).joinToString(" ").ifBlank { null }
            }
        } ?: t.noData
    }

    private fun texts(languageTag: String): Texts = when (languageTag.substringBefore('-').substringBefore('_').lowercase()) {
        "pt" -> Portuguese
        "es" -> Spanish
        else -> English
    }

    private val RAIN = WeatherCondition(precipitation = Precipitation.RAIN)

    private abstract class Texts {
        abstract val noData: String

        abstract fun condition(condition: WeatherCondition): String

        abstract fun degrees(value: Int): String

        abstract fun now(now: WeatherNow, withCondition: Boolean): String?

        abstract fun todayRange(day: DaySummary, currentHour: Int, withRain: Boolean): String?

        abstract fun tomorrow(day: DaySummary, withCondition: Boolean): String?

        abstract fun rainNow(now: WeatherNow?, today: DaySummary?, currentHour: Int): String

        abstract fun rainOn(day: DaySummary, tomorrow: Boolean, umbrella: Boolean): String

        /** Whole millimetres; under 1 mm said as "less than 1". */
        fun mm(value: Double): Int = value.roundToInt()

        /** The precipitation of a wet day. */
        fun wetOf(day: DaySummary): WeatherCondition = day.condition?.takeIf { it.wet } ?: RAIN

        /** The first wet hour is still to come (not the current one). */
        fun later(day: DaySummary, currentHour: Int?): Int? = day.firstWetHour?.takeIf { currentHour == null || it > currentHour }
    }

    private object Portuguese : Texts() {
        override val noData = "Não encontrei a previsão para esse período."

        override fun condition(condition: WeatherCondition): String {
            val sky = when (condition.sky) {
                Sky.CLEAR -> "céu limpo"
                Sky.FAIR -> "poucas nuvens"
                Sky.PARTLY_CLOUDY -> "céu parcialmente nublado"
                Sky.CLOUDY -> "céu nublado"
                Sky.FOG -> "neblina"
                null -> null
            }
            if (sky != null) return sky
            val base = when (condition.precipitation) {
                Precipitation.SNOW -> when (condition.intensity) {
                    Intensity.LIGHT -> "neve fraca"
                    Intensity.MODERATE -> "neve"
                    Intensity.HEAVY -> "neve forte"
                }
                Precipitation.SLEET -> "chuva com neve"
                else -> if (condition.showers) {
                    if (condition.intensity == Intensity.HEAVY) "pancadas de chuva fortes" else "pancadas de chuva"
                } else {
                    when (condition.intensity) {
                        Intensity.LIGHT -> "chuva fraca"
                        Intensity.MODERATE -> "chuva"
                        Intensity.HEAVY -> "chuva forte"
                    }
                }
            }
            return if (condition.thunder) "$base e trovoadas" else base
        }

        override fun degrees(value: Int): String {
            val number = if (value < 0) "menos ${-value}" else "$value"
            return if (value == 1 || value == -1) "$number grau" else "$number graus"
        }

        private fun number(value: Int) = if (value < 0) "menos ${-value}" else "$value"

        private fun fromHour(hour: Int) = when (hour) {
            0 -> "a partir da meia-noite"
            1 -> "a partir da 1 hora"
            12 -> "a partir do meio-dia"
            else -> "a partir das $hour horas"
        }

        private fun amount(mm: Double) = when (val value = mm(mm)) {
            0 -> "menos de 1 milímetro"
            1 -> "cerca de 1 milímetro"
            else -> "cerca de $value milímetros"
        }

        override fun now(now: WeatherNow, withCondition: Boolean): String? {
            val temperature = now.temperature ?: return now.condition?.let { "Agora: ${condition(it)}." }
            val condition = now.condition?.takeIf { withCondition }?.let { ", com ${condition(it)}" }.orEmpty()
            return "Agora faz ${degrees(temperature)}$condition."
        }

        private fun range(day: DaySummary): String? {
            val max = day.maxTemperature ?: return null
            val min = day.minTemperature ?: max
            return if (max == min) "cerca de ${degrees(max)}" else "máxima de ${number(max)} e mínima de ${degrees(min)}"
        }

        override fun todayRange(day: DaySummary, currentHour: Int, withRain: Boolean): String? {
            val range = range(day)
            val rain = when {
                !withRain -> ""
                day.wet -> ", com ${condition(wetOf(day))}" +
                    (later(day, currentHour)?.let { " ${fromHour(it)}" }.orEmpty())
                else -> ", sem chuva prevista"
            }
            if (range == null) return if (rain.isEmpty()) null else "Hoje$rain."
            return "Hoje, $range$rain."
        }

        override fun tomorrow(day: DaySummary, withCondition: Boolean): String? {
            val range = range(day) ?: return null
            val condition = when {
                !withCondition -> ""
                day.wet -> ", com ${condition(wetOf(day))}" + (day.firstWetHour?.let { " ${fromHour(it)}" }.orEmpty()) +
                    ", ${amount(day.precipitationMm)}"
                else -> day.condition?.let { ", com ${condition(it)}" }.orEmpty()
            }
            return "Amanhã, $range$condition."
        }

        override fun rainNow(now: WeatherNow?, today: DaySummary?, currentHour: Int): String {
            if (now?.precipitating == true) return "Sim, agora há ${condition(now.condition ?: RAIN)}."
            val laterHour = today?.takeIf { it.wet }?.let { later(it, currentHour) }
            return "Não, agora não está chovendo." + when {
                laterHour != null && today != null -> " Mas há previsão de ${condition(wetOf(today))} ${fromHour(laterHour)}."
                today != null && !today.wet -> " E não há chuva prevista para o resto do dia."
                else -> ""
            }
        }

        override fun rainOn(day: DaySummary, tomorrow: Boolean, umbrella: Boolean): String {
            val label = if (tomorrow) "amanhã" else "hoje"
            if (!day.wet) return if (umbrella) "Não precisa: não há chuva prevista para $label." else "Não, não há chuva prevista para $label."
            val start = day.firstWetHour?.let { " ${fromHour(it)}" }.orEmpty()
            val what = condition(wetOf(day))
            return if (umbrella) {
                "Sim, leve guarda-chuva: há previsão de $what $label$start."
            } else {
                "Sim, há previsão de $what $label$start, ${amount(day.precipitationMm)}."
            }
        }
    }

    private object English : Texts() {
        override val noData = "I couldn't find the forecast for that time."

        override fun condition(condition: WeatherCondition): String {
            val sky = when (condition.sky) {
                Sky.CLEAR -> "clear skies"
                Sky.FAIR -> "mostly clear skies"
                Sky.PARTLY_CLOUDY -> "partly cloudy skies"
                Sky.CLOUDY -> "cloudy skies"
                Sky.FOG -> "fog"
                null -> null
            }
            if (sky != null) return sky
            val base = when (condition.precipitation) {
                Precipitation.SNOW -> when (condition.intensity) {
                    Intensity.LIGHT -> "light snow"
                    Intensity.MODERATE -> "snow"
                    Intensity.HEAVY -> "heavy snow"
                }
                Precipitation.SLEET -> "sleet"
                else -> if (condition.showers) {
                    if (condition.intensity == Intensity.HEAVY) "heavy rain showers" else "rain showers"
                } else {
                    when (condition.intensity) {
                        Intensity.LIGHT -> "light rain"
                        Intensity.MODERATE -> "rain"
                        Intensity.HEAVY -> "heavy rain"
                    }
                }
            }
            return if (condition.thunder) "$base and thunderstorms" else base
        }

        override fun degrees(value: Int): String {
            val number = if (value < 0) "minus ${-value}" else "$value"
            return if (value == 1 || value == -1) "$number degree" else "$number degrees"
        }

        private fun number(value: Int) = if (value < 0) "minus ${-value}" else "$value"

        private fun fromHour(hour: Int) = "from " + when (hour) {
            0 -> "midnight"
            12 -> "noon"
            in 1..11 -> "$hour AM"
            else -> "${hour - 12} PM"
        }

        private fun amount(mm: Double) = when (val value = mm(mm)) {
            0 -> "less than 1 millimeter"
            1 -> "about 1 millimeter"
            else -> "about $value millimeters"
        }

        override fun now(now: WeatherNow, withCondition: Boolean): String? {
            val temperature = now.temperature ?: return now.condition?.let { "Right now: ${condition(it)}." }
            val condition = now.condition?.takeIf { withCondition }?.let { ", with ${condition(it)}" }.orEmpty()
            return "It's ${degrees(temperature)} now$condition."
        }

        private fun range(day: DaySummary): String? {
            val max = day.maxTemperature ?: return null
            val min = day.minTemperature ?: max
            return if (max == min) "around ${degrees(max)}" else "a high of ${number(max)} and a low of ${degrees(min)}"
        }

        override fun todayRange(day: DaySummary, currentHour: Int, withRain: Boolean): String? {
            val range = range(day)
            val rain = when {
                !withRain -> ""
                day.wet -> ", with ${condition(wetOf(day))}" +
                    (later(day, currentHour)?.let { " ${fromHour(it)}" }.orEmpty())
                else -> ", with no rain expected"
            }
            if (range == null) return if (rain.isEmpty()) null else "Today$rain."
            return "Today, $range$rain."
        }

        override fun tomorrow(day: DaySummary, withCondition: Boolean): String? {
            val range = range(day) ?: return null
            val condition = when {
                !withCondition -> ""
                day.wet -> ", with ${condition(wetOf(day))}" + (day.firstWetHour?.let { " ${fromHour(it)}" }.orEmpty()) +
                    ", ${amount(day.precipitationMm)}"
                else -> day.condition?.let { ", with ${condition(it)}" }.orEmpty()
            }
            return "Tomorrow, $range$condition."
        }

        override fun rainNow(now: WeatherNow?, today: DaySummary?, currentHour: Int): String {
            if (now?.precipitating == true) return "Yes, there's ${condition(now.condition ?: RAIN)} right now."
            val laterHour = today?.takeIf { it.wet }?.let { later(it, currentHour) }
            return "No, it's not raining right now." + when {
                laterHour != null && today != null -> " But expect ${condition(wetOf(today))} ${fromHour(laterHour)}."
                today != null && !today.wet -> " And no rain is expected for the rest of the day."
                else -> ""
            }
        }

        override fun rainOn(day: DaySummary, tomorrow: Boolean, umbrella: Boolean): String {
            val label = if (tomorrow) "tomorrow" else "today"
            if (!day.wet) return if (umbrella) "No need: no rain is expected $label." else "No, no rain is expected $label."
            val start = day.firstWetHour?.let { " ${fromHour(it)}" }.orEmpty()
            val what = condition(wetOf(day))
            return if (umbrella) {
                "Yes, take an umbrella: expect $what $label$start."
            } else {
                "Yes, expect $what $label$start, ${amount(day.precipitationMm)}."
            }
        }
    }

    private object Spanish : Texts() {
        override val noData = "No encontré el pronóstico para ese momento."

        override fun condition(condition: WeatherCondition): String {
            val sky = when (condition.sky) {
                Sky.CLEAR -> "cielo despejado"
                Sky.FAIR -> "pocas nubes"
                Sky.PARTLY_CLOUDY -> "cielo parcialmente nublado"
                Sky.CLOUDY -> "cielo nublado"
                Sky.FOG -> "niebla"
                null -> null
            }
            if (sky != null) return sky
            val base = when (condition.precipitation) {
                Precipitation.SNOW -> when (condition.intensity) {
                    Intensity.LIGHT -> "nieve débil"
                    Intensity.MODERATE -> "nieve"
                    Intensity.HEAVY -> "nieve fuerte"
                }
                Precipitation.SLEET -> "aguanieve"
                else -> if (condition.showers) {
                    if (condition.intensity == Intensity.HEAVY) "chubascos fuertes" else "chubascos"
                } else {
                    when (condition.intensity) {
                        Intensity.LIGHT -> "lluvia débil"
                        Intensity.MODERATE -> "lluvia"
                        Intensity.HEAVY -> "lluvia fuerte"
                    }
                }
            }
            return if (condition.thunder) "$base y tormentas" else base
        }

        override fun degrees(value: Int): String {
            val number = if (value < 0) "menos ${-value}" else "$value"
            return if (value == 1 || value == -1) "$number grado" else "$number grados"
        }

        private fun number(value: Int) = if (value < 0) "menos ${-value}" else "$value"

        private fun fromHour(hour: Int) = when (hour) {
            0 -> "a partir de la medianoche"
            1 -> "a partir de la una"
            12 -> "a partir del mediodía"
            else -> "a partir de las $hour horas"
        }

        private fun amount(mm: Double) = when (val value = mm(mm)) {
            0 -> "menos de 1 milímetro"
            1 -> "alrededor de 1 milímetro"
            else -> "unos $value milímetros"
        }

        override fun now(now: WeatherNow, withCondition: Boolean): String? {
            val temperature = now.temperature ?: return now.condition?.let { "Ahora: ${condition(it)}." }
            val condition = now.condition?.takeIf { withCondition }?.let { ", con ${condition(it)}" }.orEmpty()
            return "Ahora hace ${degrees(temperature)}$condition."
        }

        private fun range(day: DaySummary): String? {
            val max = day.maxTemperature ?: return null
            val min = day.minTemperature ?: max
            return if (max == min) "alrededor de ${degrees(max)}" else "máxima de ${number(max)} y mínima de ${degrees(min)}"
        }

        override fun todayRange(day: DaySummary, currentHour: Int, withRain: Boolean): String? {
            val range = range(day)
            val rain = when {
                !withRain -> ""
                day.wet -> ", con ${condition(wetOf(day))}" +
                    (later(day, currentHour)?.let { " ${fromHour(it)}" }.orEmpty())
                else -> ", sin lluvia prevista"
            }
            if (range == null) return if (rain.isEmpty()) null else "Hoy$rain."
            return "Hoy, $range$rain."
        }

        override fun tomorrow(day: DaySummary, withCondition: Boolean): String? {
            val range = range(day) ?: return null
            val condition = when {
                !withCondition -> ""
                day.wet -> ", con ${condition(wetOf(day))}" + (day.firstWetHour?.let { " ${fromHour(it)}" }.orEmpty()) +
                    ", ${amount(day.precipitationMm)}"
                else -> day.condition?.let { ", con ${condition(it)}" }.orEmpty()
            }
            return "Mañana, $range$condition."
        }

        override fun rainNow(now: WeatherNow?, today: DaySummary?, currentHour: Int): String {
            if (now?.precipitating == true) return "Sí, ahora hay ${condition(now.condition ?: RAIN)}."
            val laterHour = today?.takeIf { it.wet }?.let { later(it, currentHour) }
            return "No, ahora no está lloviendo." + when {
                laterHour != null && today != null -> " Pero se espera ${condition(wetOf(today))} ${fromHour(laterHour)}."
                today != null && !today.wet -> " Y no se espera lluvia el resto del día."
                else -> ""
            }
        }

        override fun rainOn(day: DaySummary, tomorrow: Boolean, umbrella: Boolean): String {
            val label = if (tomorrow) "mañana" else "hoy"
            if (!day.wet) return if (umbrella) "No hace falta: no se espera lluvia $label." else "No, no se espera lluvia $label."
            val start = day.firstWetHour?.let { " ${fromHour(it)}" }.orEmpty()
            val what = condition(wetOf(day))
            return if (umbrella) {
                "Sí, lleva paraguas: se espera $what $label$start."
            } else {
                "Sí, se espera $what $label$start, ${amount(day.precipitationMm)}."
            }
        }
    }
}
