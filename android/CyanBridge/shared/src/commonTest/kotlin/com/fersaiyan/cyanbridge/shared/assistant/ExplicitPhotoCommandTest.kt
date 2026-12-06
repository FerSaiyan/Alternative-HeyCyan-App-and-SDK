package com.fersaiyan.cyanbridge.shared.assistant

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** "Hey Cyan, foto, …": a photo keyword at the start always takes one photo; the rest is the question. */
class ExplicitPhotoCommandTest {
    /** Transcript → (keyword, question); question null = the default image question. */
    private val photos = listOf(
        // pt-BR, every keyword
        Triple("foto", "foto", null),
        Triple("Hey Cyan, foto", "foto", null),
        Triple("Foto, o que é isso?", "foto", "o que é isso?"),
        Triple("foto e me diz a validade", "foto", "me diz a validade"),
        Triple("Foto do cachorro", "foto", "Foto do cachorro"),
        Triple("olhe e me diz o que é", "olhe", "me diz o que é"),
        Triple("Olha, quanto custa?", "olha", "quanto custa?"),
        Triple("veja se tem pão vencido", "veja", "veja se tem pão vencido"),
        Triple("Vê se a porta está fechada", "vê", "Vê se a porta está fechada"),
        Triple("câmera, que planta é essa", "câmera", "que planta é essa"),
        Triple("camera", "camera", null),
        Triple("observe a cena", "observe", "observe a cena"),
        Triple("procure as chaves", "procure", "procure as chaves"),
        Triple("detecte os objetos na mesa", "detecte", "detecte os objetos na mesa"),
        Triple("identifique essa planta", "identifique", "identifique essa planta"),
        Triple("analise esse documento", "analise", "analise esse documento"),
        Triple("examine a etiqueta", "examine", "examine a etiqueta"),
        Triple("encontre minha carteira", "encontre", "encontre minha carteira"),
        Triple("leia isso", "leia", "leia isso"),
        Triple("Leia pra mim a placa", "leia", "Leia pra mim a placa"),
        Triple("imagem: o que tem aqui?", "imagem", "o que tem aqui?"),
        // en
        Triple("photo what is this", "photo", "what is this"),
        Triple("Picture, describe it", "picture", "describe it"),
        Triple("Look, what is this?", "look", "what is this?"),
        Triple("look at this", "look", "look at this"),
        Triple("look for my glasses", "look", "look for my glasses"),
        Triple("Camera.", "camera", null),
        Triple("observe the street", "observe", "observe the street"),
        Triple("find my keys", "find", "find my keys"),
        Triple("search for the red cup", "search", "search for the red cup"),
        Triple("detect faces", "detect", "detect faces"),
        Triple("identify this plant", "identify", "identify this plant"),
        Triple("analyze this chart", "analyze", "analyze this chart"),
        Triple("analyse the label", "analyse", "analyse the label"),
        Triple("examine this rash", "examine", "examine this rash"),
        Triple("scan this QR code", "scan", "scan this QR code"),
        Triple("Read this", "read", "Read this"),
        // es
        // The question starts at its first word (an opening "¿" is dropped).
        Triple("foto, ¿qué es esto?", "foto", "qué es esto?"),
        Triple("Mira, ¿es comestible?", "mira", "es comestible?"),
        Triple("cámara y dime qué ves", "cámara", "dime qué ves"),
        Triple("observa la calle", "observa", "observa la calle"),
        Triple("busca mis llaves", "busca", "busca mis llaves"),
        Triple("detecta el texto", "detecta", "detecta el texto"),
        Triple("identifica esta planta", "identifica", "identifica esta planta"),
        Triple("analiza esta etiqueta", "analiza", "analiza esta etiqueta"),
        Triple("examina esto", "examina", "examina esto"),
        Triple("encuentra la salida", "encuentra", "encuentra la salida"),
        Triple("lee esto", "lee", "lee esto"),
        Triple("Léeme la etiqueta", "léeme", "Léeme la etiqueta"),
    )

    /** Not a photo command: mid-sentence keywords, other meanings, and ordinary questions. */
    private val notPhotos = listOf(
        "eu vi uma foto ontem",
        "tirei uma foto ontem, quando foi isso?",
        "qual a validade disso",
        "what does this photo show",
        "my camera is broken",
        "read me a story",
        "Read me a bedtime story",
        "leia uma história",
        "leia minhas mensagens",
        "read my messages",
        "lee un cuento",
        "Câmara dos deputados aprovou o projeto?",
        "ve a la tienda",
        "que horas são",
        "",
    )

    /** Web requests: a search verb with a web target, or a web-only verb. Never a photo. */
    private val webRequests = listOf(
        "look up the weather" to "look up",
        "search online for flights" to "search",
        "procure na internet o horário do jogo" to "procure",
        "procure o horário do jogo na internet" to "procure",
        "pesquise o preço do dólar" to "pesquise",
        "busca en google el clima de mañana" to "busca",
        "find out who won the game" to "find out",
        "olha na internet quem ganhou" to "olha",
        "look for flights online" to "look",
        "encontre um restaurante perto de mim" to "encontre",
        "search the web for cheap hotels" to "search",
        "leia as notícias" to "leia",
    )

    @Test
    fun aKeywordAtTheStartTakesAPhotoAndKeepsTheRestAsTheQuestion() {
        assertTrue(photos.size >= 15)
        photos.forEach { (transcript, keyword, question) ->
            val match = ExplicitPhotoCommand.parse(transcript)
            assertEquals(ExplicitPhotoCommand.Photo(keyword, question), match, transcript)
        }
    }

    @Test
    fun keywordsElsewhereOrWithOtherMeaningsAreNotPhotoCommands() {
        assertTrue(notPhotos.size >= 10)
        val wrong = notPhotos.filter { ExplicitPhotoCommand.parse(it) is ExplicitPhotoCommand.Photo }
        assertTrue(wrong.isEmpty(), "Should not take a photo: $wrong")
    }

    @Test
    fun searchingTheWebIsAWebRequestNeverAPhoto() {
        webRequests.forEach { (transcript, keyword) ->
            assertEquals(ExplicitPhotoCommand.Web(keyword), ExplicitPhotoCommand.parse(transcript), transcript)
        }
    }

    @Test
    fun customKeywordsMatchAtTheStartLongestFirst() {
        val custom = listOf("pastel", "pastel de queijo")
        assertEquals(
            ExplicitPhotoCommand.Photo("pastel de queijo", "qual a validade", custom = true),
            ExplicitPhotoCommand.parse("Pastel de queijo, qual a validade", custom),
        )
        assertEquals(ExplicitPhotoCommand.Photo("pastel", null, custom = true), ExplicitPhotoCommand.parse("pastel", custom))
        assertNull(ExplicitPhotoCommand.parse("eu comi pastel de queijo", custom))
        // Accents and case do not matter.
        assertEquals("qual o preço", (ExplicitPhotoCommand.parse("PASTEL DE QUEIJÓ qual o preço", listOf("pastel de queijo")) as ExplicitPhotoCommand.Photo).question)
    }

    @Test
    fun decomposedAccentsStillMatchTheAccentedKeywords() {
        assertEquals("vê", (ExplicitPhotoCommand.parse("Vê se tem pão") as ExplicitPhotoCommand.Photo).keyword)
        assertEquals("cámara", (ExplicitPhotoCommand.parse("cámara") as ExplicitPhotoCommand.Photo).keyword)
    }

    @Test
    fun builtInKeywordsAreKnown() {
        assertTrue(ExplicitPhotoCommand.isBuiltInKeyword("Foto"))
        assertTrue(ExplicitPhotoCommand.isBuiltInKeyword("vê"))
        assertTrue(!ExplicitPhotoCommand.isBuiltInKeyword("ve"))
        assertTrue(!ExplicitPhotoCommand.isBuiltInKeyword("pastel de queijo"))
    }
}
