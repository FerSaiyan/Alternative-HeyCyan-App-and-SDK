package com.fersaiyan.cyanbridge.shared.assistant

import com.fersaiyan.cyanbridge.ai.image.ImageThumbnailQuality

/**
 * How detailed the glasses photo for a spoken question must be (SMART, Android and iOS). Most questions about the view
 * ("o que estou vendo", "o que tenho na mão", a colour) are answered from the small AI thumbnail, which crosses
 * Bluetooth in ~2 s; reading text (a label, a price, a barcode, a screen, a brand) needs the sharper photo, which takes
 * ~10 s at ~4 KB/s (2026-11-30, iPhone 16e: 22-52 KB at 512x384, transfer 3.6-10.8 s, half of the time to the answer).
 */
object QuestionPhotoDetail {
    enum class Level {
        /** The AI thumbnail at [FAST_QUALITY]. */
        FAST,

        /** The glasses' larger AI photo (iOS QCSDK AI-photo mode, 512x384; Android: the "Detailed" quality). */
        SHARP,
    }

    /**
     * Thumbnail quality of [Level.FAST] photos. On the M02 (HeyCyan) glasses "Clearer" (Android's default) is
     * 640x480, ~66 KB (2026-11-30): larger than the 512x384 AI photo. A lower level is the fast one.
     */
    val FAST_QUALITY = ImageThumbnailQuality.QUICK

    /** SMART rules (TranscriptVisionIntent) about text in view. */
    private val TEXT_RULES = listOf("-read", "-written", "-screen", "-price", "-label", "-label-bare")

    /** Words that ask for something to be read (accent-free, lower case). */
    private val TEXT_WORDS = setOf(
        // Portuguese
        "ler", "leia", "leitura", "lendo", "escrito", "escrita", "texto", "textos", "letra", "letras", "rotulo", "etiqueta",
        "codigo", "barras", "numero", "numeros", "marca", "modelo", "preco", "validade", "vencimento", "bula", "placa",
        "cardapio", "ingredientes", "transcreva", "transcrever", "traduza", "traduzir", "titulo", "nome", "endereco", "regua",
        // English
        "read", "reading", "text", "written", "label", "code", "barcode", "number", "brand", "model", "price", "expiry",
        "expiration", "ingredients", "sign", "menu", "translate", "title", "name",
        // Spanish
        "leer", "lee", "leeme", "etiqueta", "numero", "precio", "caducidad", "traduce", "letrero",
    )

    /** The level for a question (or a voice command's prompt); null or blank text: [Level.FAST]. */
    fun forQuestion(text: String?): Level {
        if (text.isNullOrBlank()) return Level.FAST
        val rule = TranscriptVisionIntent.classify(text).rule
        if (rule != null && TEXT_RULES.any { rule.endsWith(it) }) return Level.SHARP
        val words = plainWords(text)
        return if (words.any { it in TEXT_WORDS }) Level.SHARP else Level.FAST
    }

    private fun plainWords(text: String): List<String> =
        text.lowercase()
            .map { ACCENTS[it] ?: it }
            .joinToString("")
            .split(Regex("[^a-z0-9]+"))
            .filter { it.isNotEmpty() }

    private val ACCENTS: Map<Char, Char> = buildMap {
        "áàâãä".forEach { put(it, 'a') }
        "éèêë".forEach { put(it, 'e') }
        "íìîï".forEach { put(it, 'i') }
        "óòôõö".forEach { put(it, 'o') }
        "úùûü".forEach { put(it, 'u') }
        put('ç', 'c')
        put('ñ', 'n')
    }
}
