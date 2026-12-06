package com.fersaiyan.cyanbridge.shared.assistant

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** SMART spoken questions: which transcripts take a glasses photo and which are answered by voice. */
class TranscriptVisionIntentTest {
    private val cameraPt = listOf(
        // Real transcripts from the iPhone 13 device log (2026-11-25).
        "O que eu estou vendo",
        "Pelo que eu estou vendo",
        "Essa água é com ou sem gás que estou segurando na minha mão",
        "o que estou vendo?",
        "o que é isso?",
        "essa água é com gás?",
        "leia isso",
        "Lê isso pra mim",
        "qual a cor disso",
        "quanto custa isso",
        "O que tá escrito aqui?",
        "Que marca é essa?",
        "Esse remédio serve pra quê?",
        "Que planta é essa?",
        "Isso tem glúten?",
        "O que tem na minha frente?",
        "Descreve o que tem ao meu redor",
        "Qual a cor da minha camisa?",
        "Tô olhando pra uma placa, o que ela diz?",
        "Quem é esse cara?",
        "Me diz o que você está vendo",
        "Essa fruta tá madura?",
        "Quantas calorias tem isso aqui?",
        "Traduz essa placa pra mim",
        "Qual é o nome dessa planta?",
        "O que tem escrito nessa embalagem?",
        "Que planta é esta?",
        "Esta planta é venenosa?",
        "o que e isso", // no accents
        "QUANTO CUSTA ISSO",
    )

    private val cameraEn = listOf(
        "What am I looking at?",
        "what am I looking at",
        "read this",
        "what is this",
        "describe what's in front of me",
        "What's this?",
        "How much is this?",
        "What color is this shirt?",
        "Can you read the sign for me?",
        "What does this label say?",
        "Is this milk still good?",
        "What brand are these shoes?",
        "What is that building?",
        "Who is this person?",
        "What am I holding?",
        "What's in my hand?",
        "Do you see the price tag?",
        "Take a look and tell me what's around me",
        "What color is my jacket?",
        "Look at that, is it a hawk?",
        "Translate this menu",
        "what colour is it",
    )

    private val cameraEs = listOf(
        "¿Qué estoy viendo?",
        "¿Qué es esto?",
        "Lee esto",
        "Léeme esto por favor",
        "¿Cuánto cuesta esto?",
        "¿De qué color es esta camisa?",
        "¿Qué dice aquí?",
        "¿Qué tengo en la mano?",
        "¿Qué hay delante de mí?",
        "¿Esta fruta está madura?",
        "¿Qué marca es esa?",
        "Describe lo que ves",
        "¿Qué planta es esta?",
        "¿Esto tiene gluten?",
        "Mira esto, ¿es comestible?",
    )

    private val cameraOther = listOf(
        "Was ist das?",
        "Was kostet das hier?",
        "Lies mir das vor",
        "Welche Farbe hat dieses Hemd?",
        "Qu'est-ce que c'est ?",
        "C'est quoi ça ?",
        "Lis-moi ça",
        "Qu'est-ce qu'il y a devant moi ?",
        "Combien coûte cette bouteille ?",
        "Cos'è questo?",
        "Cosa sto guardando?",
        "Leggimi questa etichetta",
        "Quanto costa questa bottiglia?",
        "Cosa c'è scritto qui?",
    )

    private val voicePt = listOf(
        // Real transcript from the device log.
        "Qual a capital da Cracóvia",
        "qual a capital da Polônia",
        "que horas são",
        "me conta uma piada",
        "Como está o tempo hoje?",
        "como esta o transito agora", // no accents: the verb "está"
        "Vai chover essa semana?",
        "Quanto está o dólar hoje?",
        "Quem ganhou o jogo do Flamengo ontem?",
        "Qual a cor da bandeira do Brasil?",
        "Quanto custa um iPhone?",
        "Está chovendo em São Paulo?",
        "Onde está a Torre Eiffel?",
        "Por que o céu é azul?",
        "A farmácia está aberta agora?",
        "o voo para lisboa esta atrasado",
        "Esse fim de semana vai fazer sol?",
        "Como faço um bolo de cenoura?",
        "Me lembra de beber água às três horas",
        "Por isso eu pergunto: quantos habitantes tem o Japão?",
        "Que música é essa?",
        "O que tem aqui perto para comer?",
        "Quanto é dois mais dois?",
        "Qual é a minha cor favorita?",
    )

    private val voiceEn = listOf(
        "What's the capital of Poland?",
        "What time is it?",
        "Tell me a joke",
        "What's the weather like this weekend?",
        "Is it true that coffee is bad for you?",
        "What color is the sky on Mars?",
        "How much does a Tesla Model 3 cost?",
        "Who won the World Cup in 2022?",
        "Read me a bedtime story",
        "Set a timer for ten minutes",
        "How do you say thank you in Japanese?",
        "Is it going to rain today?",
        "What's on my calendar this afternoon?",
        "Who dies at the end of Titanic?",
        "What is this song?",
        "What's there to do in Lisbon?",
    )

    private val voiceEs = listOf(
        "¿Cuál es la capital de Francia?",
        "¿Qué hora es?",
        "Cuéntame un chiste",
        "¿Cómo está el clima en Madrid?",
        "como esta el clima hoy",
        "¿Dónde está la estación de tren?",
        "¿Cuánto cuesta un billete a Barcelona?",
        "¿Va a llover esta semana?",
        "¿Cómo estás?",
        "¿Quién ganó el partido anoche?",
        "¿De qué color es la bandera de España?",
        "¿Qué canción es esta?",
        "¿Qué le está pasando a la economía?",
        "¿Qué hay al este de Madrid?",
    )

    private val voiceOther = listOf(
        "Wie spät ist es?",
        "Was ist die Hauptstadt von Polen?",
        "Wird es dieses Wochenende regnen?",
        "Was ist das beste Restaurant in Berlin?",
        "Quelle est la capitale de l'Italie ?",
        "Quel temps fera-t-il cette semaine ?",
        "C'est quoi la capitale du Canada ?",
        "Qual è la capitale della Spagna?",
        "Che tempo fa questa settimana?",
        "Raccontami una barzelletta",
    )

    /** Product labels and readings about a held or nearby thing (2026-11-25 SMART extension). */
    private val cameraLabels = listOf(
        // pt
        "Qual a validade desse pão?",
        "Quando vence isso?",
        "Data de vencimento?",
        "Isso está vencido?",
        "Quais os ingredientes?",
        "Quantas calorias tem?",
        "Isso tem lactose?",
        "Tem glúten?",
        "Quanto custa?",
        "Pra que serve esse remédio?",
        "Como uso isso?",
        "Qual o tamanho?",
        "O que diz essa etiqueta?",
        "O que diz essa tela?",
        "Que horas marca esse relógio?",
        "Qual o número do ônibus?",
        "Qual a validade do leite?",
        "O leite tá vencido?",
        "Pra que serve?",
        "Que horas marca o relógio?",
        "É sem glúten?",
        "Qual é o preço?",
        // en
        "Which bus is this?",
        "When does this expire?",
        "What are the ingredients?",
        "When does it expire?",
        "Is it still good?",
        "How many calories does it have?",
        "Does it contain peanuts?",
        "What is it for?",
        "How do I use it?",
        "What's the expiration date?",
        "What size is it?",
        "What's the expiration date of the milk?",
        "Is it gluten free?",
        // es
        "¿Cuándo caduca esto?",
        "¿Cuál es la fecha de caducidad?",
        "¿Qué ingredientes tiene?",
        "¿Cuántas calorías tiene?",
        "¿Tiene gluten?",
        "¿Para qué sirve?",
        "¿Cómo se usa?",
        "¿La leche está caducada?",
        "¿Cuál es el precio?",
        "¿Qué hora marca el reloj?",
    )

    /** Look like label questions but name no held thing, or are about a document or the clock. */
    private val voiceLabels = listOf(
        // pt
        "Qual a validade do meu passaporte?",
        "Quantas calorias tem uma banana?",
        "Quais os ingredientes de um bolo de cenoura?",
        "Quando vence o IPVA?",
        "Qual o tamanho do Brasil?",
        "Qual o número do ônibus para o aeroporto?",
        "O que é lactose?",
        "Qual é o prazo de validade de um ovo?",
        "Meu passaporte está vencido?",
        "Quando vence a fatura do cartão?",
        "Que horas são agora?",
        "O que é vegano?",
        "Qual a validade do passaporte brasileiro?",
        // en
        "How many calories are in an egg?",
        "What are the ingredients of a margarita?",
        "When does my passport expire?",
        "What is gluten?",
        "Is gluten bad for you?",
        "What time does the store open?",
        "What size shoe does Shaq wear?",
        "What's the expiration date of my passport?",
        // es
        "¿Cuántas calorías tiene una manzana?",
        "¿Cuándo caduca mi pasaporte?",
        "¿Qué es la lactosa?",
        "¿Qué hora es en Tokio?",
    )

    @Test
    fun labelQuestionsAboutAHeldThingTakeAPhoto() {
        assertTrue(cameraLabels.size + voiceLabels.size >= 40)
        val missed = cameraLabels.filterNot { TranscriptVisionIntent.needsCamera(it) }
        assertTrue(missed.isEmpty(), "Should take a photo: $missed")
        val wrong = voiceLabels.filter { TranscriptVisionIntent.needsCamera(it) }.map { it to TranscriptVisionIntent.classify(it).rule }
        assertTrue(wrong.isEmpty(), "Should stay voice-only: $wrong")
    }

    @Test
    fun labelRulesAreNamedInTheLog() {
        assertEquals("pt-label", TranscriptVisionIntent.classify("Quais os ingredientes?").rule)
        assertEquals("label-of-thing", TranscriptVisionIntent.classify("Qual a validade do leite?").rule)
        assertEquals("en-label", TranscriptVisionIntent.classify("What are the ingredients?").rule)
        assertEquals("es-label", TranscriptVisionIntent.classify("¿Tiene gluten?").rule)
    }

    @Test
    fun screensAndSignsInViewTakeAPhoto() {
        val camera = listOf(
            "Tem alguma coisa na TV", "O que está passando na televisão?", "O que aparece na tela?", "Quem está na TV agora?",
            "O que diz nessa placa", "O que está escrito no quadro", "What's on the screen?", "What is on the TV",
        )
        val voice = listOf(
            "Qual canal de TV passa futebol hoje?", "Me recomenda uma série de TV", "Como limpar a tela do celular?",
            "Qual a programação da TV hoje",
        )
        val missed = camera.filterNot { TranscriptVisionIntent.needsCamera(it) }
        assertTrue(missed.isEmpty(), "Should take a photo: $missed")
        val wrong = voice.filter { TranscriptVisionIntent.needsCamera(it) }.map { it to TranscriptVisionIntent.classify(it).rule }
        assertTrue(wrong.isEmpty(), "Should stay voice-only: $wrong")
        assertEquals("pt-screen", TranscriptVisionIntent.classify("Tem alguma coisa na TV").rule)
    }

    @Test
    fun aLowBatteryPhotoCueFollowsTheAppLanguage() {
        assertTrue(TranscriptVisionIntent.lowBatteryPhotoCue("pt-BR").startsWith("A bateria dos óculos"))
        assertTrue(TranscriptVisionIntent.lowBatteryPhotoCue("en-US").startsWith("The glasses battery"))
    }

    @Test
    fun theFailedPhotoCueFollowsTheAppLanguage() {
        assertTrue(TranscriptVisionIntent.photoFailedCue("pt-BR").startsWith("Não consegui a foto"))
        assertTrue(TranscriptVisionIntent.photoFailedCue("en").startsWith("I couldn't get a photo"))
    }

    @Test
    fun questionsAboutTheViewTakeAPhoto() {
        val all = cameraPt + cameraEn + cameraEs + cameraOther
        assertTrue(cameraPt.size + cameraEn.size + cameraEs.size >= 25)
        val missed = all.filterNot { TranscriptVisionIntent.needsCamera(it) }
        assertTrue(missed.isEmpty(), "Should take a photo: $missed")
    }

    @Test
    fun plainQuestionsAreAnsweredByVoice() {
        val all = voicePt + voiceEn + voiceEs + voiceOther
        assertTrue(voicePt.size + voiceEn.size + voiceEs.size >= 25)
        val wrong = all.filter { TranscriptVisionIntent.needsCamera(it) }
            .map { it to TranscriptVisionIntent.classify(it).rule }
        assertTrue(wrong.isEmpty(), "Should stay voice-only: $wrong")
    }

    @Test
    fun theDecisionNamesTheRuleForTheLog() {
        assertEquals("pt-seeing", TranscriptVisionIntent.classify("O que eu estou vendo").rule)
        assertEquals("deictic:isso", TranscriptVisionIntent.classify("o que é isso?").rule)
        assertEquals("attribute-mine", TranscriptVisionIntent.classify("Qual a cor da minha camisa?").rule)
        assertEquals(TranscriptVisionIntent.Decision(needsCamera = false), TranscriptVisionIntent.classify("Qual a capital da Cracóvia"))
    }

    @Test
    fun blankTranscriptsAreVoice() {
        assertFalse(TranscriptVisionIntent.needsCamera(""))
        assertFalse(TranscriptVisionIntent.needsCamera("  ?! "))
    }

    @Test
    fun decomposedAccentsMatchLikeComposedOnes() {
        // "está" written as "esta" + U+0301 is still the verb; "é" + U+0301 still matches "é".
        assertFalse(TranscriptVisionIntent.needsCamera("Como está o tempo?"))
        assertTrue(TranscriptVisionIntent.needsCamera("O que é isso?"))
    }

    @Test
    fun theNoPhotoApologyFollowsTheAppLanguage() {
        assertTrue(TranscriptVisionIntent.noPhotoCue("pt-BR").startsWith("Não consegui"))
        assertTrue(TranscriptVisionIntent.noPhotoCue("es-ES").startsWith("No pude"))
        assertTrue(TranscriptVisionIntent.noPhotoCue("en-US").startsWith("I couldn't"))
        assertTrue(TranscriptVisionIntent.noPhotoCue("xx").startsWith("I couldn't"))
    }
}
