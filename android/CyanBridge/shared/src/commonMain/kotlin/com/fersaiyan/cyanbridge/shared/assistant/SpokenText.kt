package com.fersaiyan.cyanbridge.shared.assistant

/**
 * A word of a transcript: [original] as written (case kept), [spoken] lowercase with its accents (combining marks
 * composed, so "vê" written as "ve" + U+0302 equals "vê"), [plain] lowercase without accents, and where it sits in the
 * transcript ([start] until [end], exclusive).
 */
internal class SpokenWord(val original: String, val spoken: String, val plain: String, val start: Int, val end: Int)

/** Splitting and accent folding for the SMART pre-checks (photo keywords, voice shortcuts, local intents). */
internal object SpokenText {
    /** Splits on everything but letters and digits; combining accents stay with their letter. */
    fun words(text: String): List<SpokenWord> {
        val words = mutableListOf<SpokenWord>()
        var start = -1
        fun endWord(end: Int) {
            if (start < 0) return
            val original = text.substring(start, end)
            val spoken = compose(original.lowercase())
            words += SpokenWord(original, spoken, stripAccents(spoken), start, end)
            start = -1
        }
        text.forEachIndexed { index, c ->
            if (c.isLetterOrDigit() || isCombiningAccent(c)) {
                if (start < 0) start = index
            } else {
                endWord(index)
            }
        }
        endWord(text.length)
        return words
    }

    /** The accent-free lowercase words joined by single spaces. */
    fun plain(text: String): String = words(text).joinToString(" ") { it.plain }

    fun isCombiningAccent(c: Char) = c in '̀'..'ͯ'

    fun stripAccents(word: String): String = buildString(word.length) {
        for (c in word) {
            when (c) {
                'à', 'á', 'â', 'ã', 'ä', 'å' -> append('a')
                'ç' -> append('c')
                'è', 'é', 'ê', 'ë' -> append('e')
                'ì', 'í', 'î', 'ï' -> append('i')
                'ñ' -> append('n')
                'ò', 'ó', 'ô', 'õ', 'ö', 'ø' -> append('o')
                'ù', 'ú', 'û', 'ü' -> append('u')
                'ý', 'ÿ' -> append('y')
                'ß' -> append("ss")
                'œ' -> append("oe")
                'æ' -> append("ae")
                else -> if (!isCombiningAccent(c)) append(c)
            }
        }
    }

    /** Lowercase letter + combining mark → the precomposed letter, for the accents pt/es/fr/de/it use. */
    private val COMPOSED: Map<String, Char> = buildMap {
        val marks = mapOf('̀' to "àèìòù", '́' to "áéíóú", '̂' to "âêîôû", '̃' to "ã\u0000\u0000õ\u0000", '̈' to "äëïöü")
        val bases = "aeiou"
        marks.forEach { (mark, composed) ->
            bases.forEachIndexed { i, base -> composed[i].takeIf { it != '\u0000' }?.let { put("$base$mark", it) } }
        }
        put("ñ", 'ñ')
        put("ç", 'ç')
    }

    private fun compose(word: String): String {
        if (word.none(::isCombiningAccent)) return word
        val out = StringBuilder(word.length)
        for (c in word) {
            val last = out.lastOrNull()
            val composed = if (isCombiningAccent(c) && last != null) COMPOSED["$last$c"] else null
            if (composed != null) out[out.length - 1] = composed else out.append(c)
        }
        return out.toString()
    }

    /** Words of the wake phrase a transcript may still start with ("Hey Cyan, …"). */
    val WAKE_WORDS = setOf("hey", "hei", "ei", "ey", "oi", "ok", "okay", "cyan", "cian", "saian", "sayan", "siane", "sian")

    /** Index of the first word after the wake words and a leading "please" / "por favor". */
    fun firstContentWord(words: List<SpokenWord>): Int {
        var i = 0
        while (i < words.size) {
            val w = words[i].plain
            when {
                w in WAKE_WORDS -> i++
                w == "please" -> i++
                w == "por" && words.getOrNull(i + 1)?.plain == "favor" -> i += 2
                else -> return i
            }
        }
        return i
    }

    /** True when the words from [from] start with [phrase] (accent-free words). */
    fun startsWith(words: List<SpokenWord>, from: Int, phrase: List<String>): Boolean =
        phrase.isNotEmpty() && from + phrase.size <= words.size && phrase.indices.all { words[from + it].plain == phrase[it] }

    /** The transcript from word [index] on, without leading punctuation; null when nothing is left. */
    fun rest(text: String, words: List<SpokenWord>, index: Int): String? =
        words.getOrNull(index)?.let { text.substring(it.start).trim().trimEnd(',', ';').trim() }?.takeIf { it.isNotBlank() }

    /** True when punctuation (",", ":", ".", "!", "?", ";", "-") separates word [index] from the next one. */
    fun punctuationAfter(text: String, words: List<SpokenWord>, index: Int): Boolean {
        val end = words[index].end
        val next = words.getOrNull(index + 1)?.start ?: text.length
        return text.substring(end, next).any { it in ",:.;!?–—-" }
    }
}
