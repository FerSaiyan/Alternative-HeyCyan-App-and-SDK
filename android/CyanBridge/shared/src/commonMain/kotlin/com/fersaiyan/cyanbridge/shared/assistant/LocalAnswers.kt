package com.fersaiyan.cyanbridge.shared.assistant

import com.fersaiyan.cyanbridge.shared.weather.MetNorwayClient
import com.fersaiyan.cyanbridge.shared.weather.WeatherSentences
import com.fersaiyan.cyanbridge.shared.weather.WeatherSummarizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** A local answer: [spoken] is said; [chatText] goes to the Glasses chat (with the weather attribution). */
data class LocalAnswer(val spoken: String, val chatText: String = spoken)

/** Questions the phone answers itself ([LocalIntent]); GlassesAssistant asks before any model. */
interface AssistantLocalAnswers {
    /** The local intent of [question], or null for everything else. Instant, no I/O. */
    fun match(question: String): LocalIntent? = LocalIntentClassifier.classify(question)

    suspend fun answer(intent: LocalIntent): LocalAnswer
}

/** The phone clock for a day: [weekday] 1 = Monday … 7 = Sunday. */
data class ClockReading(val year: Int, val month: Int, val day: Int, val weekday: Int, val hour: Int, val minute: Int)

/** Where the phone is, for the weather. */
sealed interface DeviceLocation {
    /** [ageMs]: how old the fix is; [source] for the log ("fresh", "last known", "saved"). */
    data class Fix(val latitude: Double, val longitude: Double, val ageMs: Long, val source: String) : DeviceLocation

    /** Location is off for the app (or for the phone). */
    data object Denied : DeviceLocation

    /** Not asked yet and the app is in the background: iOS can only ask with the app open. */
    data object NeedsApp : DeviceLocation

    data object Unavailable : DeviceLocation
}

/** The fixed sentences of the local answers, in the app language (pt, en, es, de, fr, it; notifications in all nine). */
class LocalAnswerTexts(languageTag: String) {
    val language: String = languageTag.substringBefore('-').substringBefore('_').lowercase()

    fun time(clock: ClockReading): String {
        val h = clock.hour
        val m = clock.minute
        return when (language) {
            "pt" -> {
                val hours = when (h) {
                    0 -> "É meia-noite"
                    12 -> "É meio-dia"
                    1 -> "É 1 hora"
                    else -> "São $h horas"
                }
                hours + when {
                    m == 0 -> if (h == 0 || h == 12) "." else " em ponto."
                    m == 1 -> " e 1 minuto."
                    else -> " e $m minutos."
                }
            }
            "es" -> {
                val hours = when (h) {
                    0 -> "Es medianoche"
                    12 -> "Es mediodía"
                    1 -> "Es la una"
                    else -> "Son las $h horas"
                }
                hours + when {
                    m == 0 -> if (h == 0 || h == 12) "." else " en punto."
                    m == 1 -> " y 1 minuto."
                    else -> " y $m minutos."
                }
            }
            "de" -> "Es ist $h:${two(m)} Uhr."
            "fr" -> "Il est $h h ${two(m)}."
            "it" -> when (h) {
                0 -> "È mezzanotte"
                12 -> "È mezzogiorno"
                1 -> "È l'una"
                else -> "Sono le $h"
            } + if (m == 0) " in punto." else " e $m."
            else -> {
                val twelve = if (h % 12 == 0) 12 else h % 12
                val suffix = if (h < 12) "AM" else "PM"
                if (m == 0) "It's $twelve $suffix." else "It's $twelve:${two(m)} $suffix."
            }
        }
    }

    fun date(clock: ClockReading, dayOffset: Int): String {
        val d = clock.day
        val y = clock.year
        return when (language) {
            "pt" -> {
                val day = if (d == 1) "1º" else "$d"
                val date = "${PT_WEEKDAYS[clock.weekday - 1]}, $day de ${PT_MONTHS[clock.month - 1]}"
                when {
                    dayOffset > 0 -> "Amanhã é $date."
                    dayOffset < 0 -> "Ontem foi $date."
                    else -> "Hoje é $date de $y."
                }
            }
            "es" -> {
                val date = "${ES_WEEKDAYS[clock.weekday - 1]}, $d de ${ES_MONTHS[clock.month - 1]}"
                when {
                    dayOffset > 0 -> "Mañana es $date."
                    dayOffset < 0 -> "Ayer fue $date."
                    else -> "Hoy es $date de $y."
                }
            }
            "de" -> {
                val date = "${DE_WEEKDAYS[clock.weekday - 1]}, der $d. ${DE_MONTHS[clock.month - 1]}"
                when {
                    dayOffset > 0 -> "Morgen ist $date."
                    dayOffset < 0 -> "Gestern war $date."
                    else -> "Heute ist $date $y."
                }
            }
            "fr" -> {
                val day = if (d == 1) "1er" else "$d"
                val date = "${FR_WEEKDAYS[clock.weekday - 1]} $day ${FR_MONTHS[clock.month - 1]}"
                when {
                    dayOffset > 0 -> "Demain, nous serons le $date."
                    dayOffset < 0 -> "Hier, c'était le $date."
                    else -> "Nous sommes le $date $y."
                }
            }
            "it" -> {
                val day = if (d == 1) "1º" else "$d"
                val date = "${IT_WEEKDAYS[clock.weekday - 1]} $day ${IT_MONTHS[clock.month - 1]}"
                when {
                    dayOffset > 0 -> "Domani è $date."
                    dayOffset < 0 -> "Ieri era $date."
                    else -> "Oggi è $date $y."
                }
            }
            else -> {
                val date = "${EN_WEEKDAYS[clock.weekday - 1]}, ${EN_MONTHS[clock.month - 1]} $d"
                when {
                    dayOffset > 0 -> "Tomorrow is $date."
                    dayOffset < 0 -> "Yesterday was $date."
                    else -> "Today is $date, $y."
                }
            }
        }
    }

    val notifications: String
        get() = when (language) {
            "pt" -> "O iOS não permite que apps leiam as notificações de outros apps, então não consigo ver suas mensagens."
            "es" -> "iOS no permite que las apps lean las notificaciones de otras apps, así que no puedo ver tus mensajes."
            "de" -> "iOS erlaubt Apps nicht, die Mitteilungen anderer Apps zu lesen, deshalb kann ich deine Nachrichten nicht sehen."
            "fr" -> "iOS ne permet pas aux apps de lire les notifications des autres apps, je ne peux donc pas voir vos messages."
            "it" -> "iOS non permette alle app di leggere le notifiche di altre app, quindi non posso vedere i tuoi messaggi."
            "zh" -> "iOS 不允许应用读取其他应用的通知，所以我看不到你的消息。"
            "ko" -> "iOS에서는 앱이 다른 앱의 알림을 읽을 수 없어서 메시지를 확인할 수 없어요."
            "ru" -> "iOS не разрешает приложениям читать уведомления других приложений, поэтому я не вижу ваши сообщения."
            else -> "iOS doesn't let apps read other apps' notifications, so I can't check your messages."
        }

    val locationDenied: String
        get() = when (language) {
            "pt" -> "Não tenho acesso à sua localização. Para saber o tempo, ative a localização do CyanBridge em Ajustes, Privacidade, Serviços de Localização."
            "es" -> "No tengo acceso a tu ubicación. Para saber el tiempo, activa la ubicación de CyanBridge en Ajustes, Privacidad, Localización."
            else -> "I can't use your location. To get the weather, allow location for CyanBridge in Settings, Privacy, Location Services."
        }

    val locationNeedsApp: String
        get() = when (language) {
            "pt" -> "Para saber o tempo, preciso da sua localização. Abra o CyanBridge no iPhone e pergunte de novo para permitir."
            "es" -> "Para saber el tiempo necesito tu ubicación. Abre CyanBridge en el iPhone y vuelve a preguntar para permitirlo."
            else -> "To get the weather I need your location. Open CyanBridge on the iPhone and ask again to allow it."
        }

    val locationUnavailable: String
        get() = when (language) {
            "pt" -> "Não consegui obter sua localização agora. Tente de novo em instantes."
            "es" -> "No pude obtener tu ubicación ahora. Inténtalo de nuevo en un momento."
            else -> "I couldn't get your location right now. Try again in a moment."
        }

    /** Said while iOS shows its location prompt on the phone. */
    val allowLocationPrompt: String
        get() = when (language) {
            "pt" -> "Para saber o tempo, permita o acesso à localização no iPhone."
            "es" -> "Para saber el tiempo, permite el acceso a la ubicación en el iPhone."
            else -> "To get the weather, allow location access on the iPhone."
        }

    val weatherFailed: String
        get() = when (language) {
            "pt" -> "Não consegui obter a previsão do tempo agora."
            "es" -> "No pude obtener el pronóstico del tiempo ahora."
            else -> "I couldn't get the weather forecast right now."
        }

    private fun two(value: Int) = value.toString().padStart(2, '0')

    companion object {
        /** Languages with time and date sentences; notifications have all app languages. */
        val CLOCK_LANGUAGES = setOf("pt", "en", "es", "de", "fr", "it")

        /** The app language when it has the sentences for [intent], otherwise the language the question was asked in. */
        fun languageFor(intent: LocalIntent, appLanguageTag: String): String {
            val app = appLanguageTag.substringBefore('-').substringBefore('_').lowercase()
            val supported = when (intent) {
                is LocalIntent.Time, is LocalIntent.Date -> CLOCK_LANGUAGES
                is LocalIntent.Weather -> WeatherSentences.LANGUAGES
                is LocalIntent.Notifications -> return app
            }
            return if (app in supported) app else intent.language
        }

        private val PT_WEEKDAYS = listOf("segunda-feira", "terça-feira", "quarta-feira", "quinta-feira", "sexta-feira", "sábado", "domingo")
        private val PT_MONTHS = listOf("janeiro", "fevereiro", "março", "abril", "maio", "junho", "julho", "agosto", "setembro", "outubro", "novembro", "dezembro")
        private val ES_WEEKDAYS = listOf("lunes", "martes", "miércoles", "jueves", "viernes", "sábado", "domingo")
        private val ES_MONTHS = listOf("enero", "febrero", "marzo", "abril", "mayo", "junio", "julio", "agosto", "septiembre", "octubre", "noviembre", "diciembre")
        private val EN_WEEKDAYS = listOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday")
        private val EN_MONTHS = listOf("January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December")
        private val DE_WEEKDAYS = listOf("Montag", "Dienstag", "Mittwoch", "Donnerstag", "Freitag", "Samstag", "Sonntag")
        private val DE_MONTHS = listOf("Januar", "Februar", "März", "April", "Mai", "Juni", "Juli", "August", "September", "Oktober", "November", "Dezember")
        private val FR_WEEKDAYS = listOf("lundi", "mardi", "mercredi", "jeudi", "vendredi", "samedi", "dimanche")
        private val FR_MONTHS = listOf("janvier", "février", "mars", "avril", "mai", "juin", "juillet", "août", "septembre", "octobre", "novembre", "décembre")
        private val IT_WEEKDAYS = listOf("lunedì", "martedì", "mercoledì", "giovedì", "venerdì", "sabato", "domenica")
        private val IT_MONTHS = listOf("gennaio", "febbraio", "marzo", "aprile", "maggio", "giugno", "luglio", "agosto", "settembre", "ottobre", "novembre", "dicembre")
    }
}

/**
 * The weather answer: the phone's location ([locate]), the MET Norway forecast ([client]) and [WeatherSentences].
 * Never throws: failures become a short sentence saying what is missing.
 */
class WeatherAnswers(
    private val client: MetNorwayClient,
    private val locate: suspend () -> DeviceLocation,
    private val clockMillis: () -> Long,
    /** The phone's offset from UTC at an instant, in seconds. */
    private val utcOffsetSeconds: (epochMillis: Long) -> Int,
    private val log: (String) -> Unit = {},
    private val timeoutMs: Long = 10_000L,
) {
    suspend fun answer(intent: LocalIntent.Weather, languageTag: String): LocalAnswer {
        val texts = LocalAnswerTexts(languageTag)
        val location = try {
            locate()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            log("Weather: location failed: ${failure.message}")
            DeviceLocation.Unavailable
        }
        val fix = when (location) {
            is DeviceLocation.Fix -> location
            DeviceLocation.Denied -> return LocalAnswer(texts.locationDenied).also { log("Weather: location denied") }
            DeviceLocation.NeedsApp -> return LocalAnswer(texts.locationNeedsApp).also { log("Weather: location not asked yet (app in the background)") }
            DeviceLocation.Unavailable -> return LocalAnswer(texts.locationUnavailable).also { log("Weather: no location") }
        }
        log("Weather: location ${fix.source}, ${fix.ageMs / 1000} s old")
        val forecast = withTimeoutOrNull(timeoutMs) { client.forecast(fix.latitude, fix.longitude) }
            ?: Result.failure(IllegalStateException("no forecast within ${timeoutMs / 1000} s"))
        val data = forecast.getOrElse { error ->
            log("Weather: forecast failed: ${error.message}")
            return LocalAnswer(texts.weatherFailed)
        }
        val now = clockMillis()
        val report = WeatherSummarizer.report(data, now / 1000, utcOffsetSeconds(now))
        val spoken = WeatherSentences.answer(report, intent.day, intent.focus, languageTag)
        log("Weather: ${intent.label} → $spoken")
        return LocalAnswer(spoken, "$spoken\n\n${MetNorwayClient.ATTRIBUTION}")
    }
}

/** The local answers of a phone: [clock] reads the phone clock for a day offset; [weather] is null without weather. */
class DeviceLocalAnswers(
    private val languageTag: () -> String,
    private val clock: (dayOffset: Int) -> ClockReading,
    private val weather: WeatherAnswers?,
) : AssistantLocalAnswers {
    override fun match(question: String): LocalIntent? =
        LocalIntentClassifier.classify(question)?.takeUnless { it is LocalIntent.Weather && weather == null }

    override suspend fun answer(intent: LocalIntent): LocalAnswer {
        val language = LocalAnswerTexts.languageFor(intent, languageTag())
        val texts = LocalAnswerTexts(language)
        return when (intent) {
            is LocalIntent.Time -> LocalAnswer(texts.time(clock(0)))
            is LocalIntent.Date -> LocalAnswer(texts.date(clock(intent.dayOffset), intent.dayOffset))
            is LocalIntent.Notifications -> LocalAnswer(texts.notifications)
            is LocalIntent.Weather -> weather?.answer(intent, language) ?: LocalAnswer(texts.weatherFailed)
        }
    }
}
