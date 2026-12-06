package com.fersaiyan.cyanbridge.shared.assistant

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Time, date, notifications and weather questions the phone answers itself. */
class LocalIntentsTest {
    private val times = listOf(
        "que horas são" to "pt",
        "Que horas são?" to "pt",
        "Hey Cyan, que horas são agora?" to "pt",
        "me diz as horas" to "pt",
        "você sabe que horas são?" to "pt",
        "what time is it" to "en",
        "What's the time?" to "en",
        "do you know what time it is" to "en",
        "qué hora es" to "es",
        "¿Qué hora es ahora?" to "es",
        "Wie spät ist es?" to "de",
        "Quelle heure est-il ?" to "fr",
        "Che ore sono?" to "it",
    )

    private val dates = listOf(
        Triple("que dia é hoje", 0, "pt"),
        Triple("Que dia é amanhã?", 1, "pt"),
        Triple("qual a data de hoje", 0, "pt"),
        Triple("que dia da semana é hoje", 0, "pt"),
        Triple("What day is it today?", 0, "en"),
        Triple("what's the date", 0, "en"),
        Triple("what day is tomorrow", 1, "en"),
        Triple("¿Qué día es hoy?", 0, "es"),
        Triple("¿Qué día es mañana?", 1, "es"),
        Triple("Welcher Tag ist heute?", 0, "de"),
        Triple("Quel jour sommes-nous ?", 0, "fr"),
        Triple("Che giorno è oggi?", 0, "it"),
    )

    private val notifications = listOf(
        "tenho notificações?" to "pt",
        "chegou mensagem?" to "pt",
        "tenho alguma mensagem nova?" to "pt",
        "leia minhas mensagens" to "pt",
        "do I have notifications?" to "en",
        "any new messages?" to "en",
        "read my messages" to "en",
        "¿tengo notificaciones?" to "es",
        "¿Me llegó algún mensaje?" to "es",
    )

    private val weather = listOf(
        "previsão do tempo" to LocalIntent.Weather(WeatherDay.TODAY, WeatherFocus.GENERAL, "pt"),
        "Vai chover hoje?" to LocalIntent.Weather(WeatherDay.TODAY, WeatherFocus.RAIN, "pt"),
        "vai chover amanhã?" to LocalIntent.Weather(WeatherDay.TOMORROW, WeatherFocus.RAIN, "pt"),
        "Está chovendo?" to LocalIntent.Weather(WeatherDay.NOW, WeatherFocus.RAIN, "pt"),
        "qual a temperatura?" to LocalIntent.Weather(WeatherDay.TODAY, WeatherFocus.TEMPERATURE, "pt"),
        "preciso de guarda-chuva?" to LocalIntent.Weather(WeatherDay.TODAY, WeatherFocus.UMBRELLA, "pt"),
        "Como está o tempo hoje?" to LocalIntent.Weather(WeatherDay.TODAY, WeatherFocus.GENERAL, "pt"),
        "vai fazer frio amanhã?" to LocalIntent.Weather(WeatherDay.TOMORROW, WeatherFocus.TEMPERATURE, "pt"),
        "está frio lá fora?" to LocalIntent.Weather(WeatherDay.NOW, WeatherFocus.TEMPERATURE, "pt"),
        "weather" to LocalIntent.Weather(WeatherDay.TODAY, WeatherFocus.GENERAL, "en"),
        "Will it rain tomorrow?" to LocalIntent.Weather(WeatherDay.TOMORROW, WeatherFocus.RAIN, "en"),
        "Is it raining?" to LocalIntent.Weather(WeatherDay.NOW, WeatherFocus.RAIN, "en"),
        "Do I need an umbrella?" to LocalIntent.Weather(WeatherDay.TODAY, WeatherFocus.UMBRELLA, "en"),
        "What's the weather like today?" to LocalIntent.Weather(WeatherDay.TODAY, WeatherFocus.GENERAL, "en"),
        "look up the weather" to LocalIntent.Weather(WeatherDay.TODAY, WeatherFocus.GENERAL, "en"),
        "rain forecast tomorrow" to LocalIntent.Weather(WeatherDay.TOMORROW, WeatherFocus.RAIN, "en"),
        "¿Va a llover hoy?" to LocalIntent.Weather(WeatherDay.TODAY, WeatherFocus.RAIN, "es"),
        "¿Va a llover mañana?" to LocalIntent.Weather(WeatherDay.TOMORROW, WeatherFocus.RAIN, "es"),
        "¿Está lloviendo?" to LocalIntent.Weather(WeatherDay.NOW, WeatherFocus.RAIN, "es"),
        "¿Qué tiempo hace?" to LocalIntent.Weather(WeatherDay.TODAY, WeatherFocus.GENERAL, "es"),
        "¿Necesito paraguas?" to LocalIntent.Weather(WeatherDay.TODAY, WeatherFocus.UMBRELLA, "es"),
    )

    /** Look alike, but need the model, the camera or another place and time. */
    private val others = listOf(
        "que horas são em Tóquio?",
        "Que horas é o jogo?",
        "que horas marca esse relógio",
        "what time is it in London",
        "What time does the store open?",
        "Vai chover em São Paulo?",
        "Vai chover essa semana?",
        "What's the weather like this weekend?",
        "¿Cómo está el clima en Madrid?",
        "Quanto tempo dura um voo para Lisboa?",
        "não tenho tempo hoje",
        "qual a temperatura do sol?",
        "Choveu ontem?",
        "how do notifications work?",
        "turn off my notifications",
        "qual a capital da Polônia",
        "Como faço um bolo de cenoura?",
        "que dia é o jogo?",
    )

    @Test
    fun timeQuestions() = times.forEach { (text, language) ->
        assertEquals(LocalIntent.Time(language), LocalIntentClassifier.classify(text), text)
    }

    @Test
    fun dateQuestions() = dates.forEach { (text, offset, language) ->
        assertEquals(LocalIntent.Date(offset, language), LocalIntentClassifier.classify(text), text)
    }

    @Test
    fun notificationQuestions() = notifications.forEach { (text, language) ->
        assertEquals(LocalIntent.Notifications(language), LocalIntentClassifier.classify(text), text)
    }

    @Test
    fun weatherQuestions() = weather.forEach { (text, intent) ->
        assertEquals(intent, LocalIntentClassifier.classify(text), text)
    }

    @Test
    fun otherQuestionsStayWithTheModelOrTheCamera() {
        val wrong = others.mapNotNull { text -> LocalIntentClassifier.classify(text)?.let { text to it } }
        assertTrue(wrong.isEmpty(), "Should not be answered on the phone: $wrong")
    }

    private val wednesday = ClockReading(year = 2026, month = 11, day = 25, weekday = 3, hour = 20, minute = 41)

    @Test
    fun theTimeIsSpokenFromThePhoneClock24HoursInPortugueseAndSpanish() {
        assertEquals("São 20 horas e 41 minutos.", LocalAnswerTexts("pt-BR").time(wednesday))
        assertEquals("É 1 hora e 1 minuto.", LocalAnswerTexts("pt-BR").time(wednesday.copy(hour = 1, minute = 1)))
        assertEquals("É meio-dia.", LocalAnswerTexts("pt").time(wednesday.copy(hour = 12, minute = 0)))
        assertEquals("São 15 horas em ponto.", LocalAnswerTexts("pt").time(wednesday.copy(hour = 15, minute = 0)))
        assertEquals("Son las 20 horas y 41 minutos.", LocalAnswerTexts("es-ES").time(wednesday))
        assertEquals("Es la una y 5 minutos.", LocalAnswerTexts("es").time(wednesday.copy(hour = 1, minute = 5)))
        assertEquals("It's 8:41 PM.", LocalAnswerTexts("en-US").time(wednesday))
        assertEquals("It's 12:05 AM.", LocalAnswerTexts("en").time(wednesday.copy(hour = 0, minute = 5)))
        assertEquals("Es ist 20:41 Uhr.", LocalAnswerTexts("de").time(wednesday))
        assertEquals("Il est 20 h 41.", LocalAnswerTexts("fr").time(wednesday))
        assertEquals("Sono le 20 e 41.", LocalAnswerTexts("it").time(wednesday))
    }

    @Test
    fun theDateIsSpokenWithTheWeekday() {
        assertEquals("Hoje é quarta-feira, 25 de novembro de 2026.", LocalAnswerTexts("pt-BR").date(wednesday, 0))
        assertEquals(
            "Amanhã é quinta-feira, 26 de novembro.",
            LocalAnswerTexts("pt-BR").date(wednesday.copy(day = 26, weekday = 4), 1),
        )
        assertEquals("Hoje é terça-feira, 1º de dezembro de 2026.", LocalAnswerTexts("pt").date(wednesday.copy(month = 12, day = 1, weekday = 2), 0))
        assertEquals("Today is Wednesday, November 25, 2026.", LocalAnswerTexts("en").date(wednesday, 0))
        assertEquals("Hoy es miércoles, 25 de noviembre de 2026.", LocalAnswerTexts("es").date(wednesday, 0))
        assertEquals("Heute ist Mittwoch, der 25. November 2026.", LocalAnswerTexts("de").date(wednesday, 0))
    }

    @Test
    fun notificationsGetAnHonestAnswerInEveryAppLanguage() {
        assertTrue(LocalAnswerTexts("pt-BR").notifications.startsWith("O iOS não permite"))
        assertTrue(LocalAnswerTexts("es").notifications.startsWith("iOS no permite"))
        assertTrue(LocalAnswerTexts("en").notifications.startsWith("iOS doesn't let"))
        assertTrue(LocalAnswerTexts("ru").notifications.startsWith("iOS не"))
    }

    @Test
    fun answersUseTheAppLanguageWhenItHasTheSentences() {
        assertEquals("pt", LocalAnswerTexts.languageFor(LocalIntent.Time("en"), "pt-BR"))
        assertEquals("en", LocalAnswerTexts.languageFor(LocalIntent.Time("en"), "zh-CN"))
        assertEquals("es", LocalAnswerTexts.languageFor(LocalIntent.Weather(WeatherDay.TODAY, WeatherFocus.RAIN, "es"), "de"))
        assertEquals("ko", LocalAnswerTexts.languageFor(LocalIntent.Notifications("en"), "ko"))
    }

    @Test
    fun deviceLocalAnswersReadTheClockForTheAskedDay() = kotlinx.coroutines.test.runTest {
        val asked = mutableListOf<Int>()
        val answers = DeviceLocalAnswers(
            languageTag = { "pt-BR" },
            clock = { offset -> asked += offset; wednesday.copy(day = 25 + offset, weekday = 3 + offset) },
            weather = null,
        )
        assertEquals("São 20 horas e 41 minutos.", answers.answer(answers.match("que horas são")!!).spoken)
        assertEquals("Amanhã é quinta-feira, 26 de novembro.", answers.answer(answers.match("que dia é amanhã")!!).spoken)
        assertEquals(listOf(0, 1), asked)
        // Without weather the question goes to the model.
        assertNull(answers.match("vai chover hoje?"))
    }
}
