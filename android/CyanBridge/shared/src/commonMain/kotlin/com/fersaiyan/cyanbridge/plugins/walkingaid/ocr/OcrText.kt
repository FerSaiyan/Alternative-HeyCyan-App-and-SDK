package com.fersaiyan.cyanbridge.plugins.walkingaid.ocr

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Text side of the Walking Aid reader (bus signs, car plates): CTC decoding, Brazilian plate format rules and the
 * "is this the one I'm waiting for?" matching. Ported from the OCR bench (2026-10-28), where target matching was what made reads reliable:
 * - plates: PP-OCRv6 small det+rec on the plate crop + format rules read 85.6 % of Mercosul plates exactly; an exact
 *   match after the format rules accepted another plate 0-0.5 % of the time, a 1-edit match 87-89 %, so plates need
 *   an exact match voted across frames;
 * - bus signs: the destination was read ("contains") in 79-80 % of signs.
 */
object OcrText {
    /**
     * Greedy CTC over [probs] (T x C, row-major; probabilities or logits). [chars] maps class index -> text, index 0
     * being the blank. [allowed] restricts decoding to those classes (plus blank), e.g. plate characters.
     */
    fun ctcGreedy(probs: FloatArray, classes: Int, chars: List<String>, allowed: BooleanArray? = null): Pair<String, Float> {
        val steps = probs.size / classes
        val out = StringBuilder()
        var confSum = 0f
        var confCount = 0
        var prev = -1
        for (t in 0 until steps) {
            var best = -1
            var bestValue = Float.NEGATIVE_INFINITY
            val base = t * classes
            for (c in 0 until classes) {
                if (allowed != null && c != 0 && !allowed[c]) continue
                val v = probs[base + c]
                if (v > bestValue) { bestValue = v; best = c }
            }
            if (best != prev && best != 0 && best in chars.indices) {
                out.append(chars[best])
                confSum += bestValue
                confCount++
            }
            prev = best
        }
        return out.toString() to (if (confCount > 0) confSum / confCount else 0f)
    }

    /** Plate characters (letters, digits and the separators plates print; separators are stripped later). */
    fun plateClassMask(chars: List<String>): BooleanArray =
        BooleanArray(chars.size) { i -> i == 0 || chars[i].length == 1 && chars[i][0].let { it.isLetterOrDigit() && it.code < 128 || it in "·-.: " } }

    fun normalize(text: String): String = text.uppercase().filter { it in 'A'..'Z' || it in '0'..'9' }

    private val LETTER_TO_DIGIT = mapOf('O' to '0', 'I' to '1', 'B' to '8', 'S' to '5', 'Z' to '2', 'G' to '6')
    private val DIGIT_TO_LETTER = LETTER_TO_DIGIT.entries.associate { (k, v) -> v to k }
    private val PLATE_PATTERNS = listOf("LLLNNNN", "LLLNLNN") // old Brazilian, Mercosul

    /**
     * The best 7-character window fitted to the old LLLNNNN or Mercosul LLLNLNN pattern, fixing O/0 I/1 B/8 S/5 Z/2
     * G/6 by position. Ties prefer the lower cost, then the rightmost window (the number follows the BRASIL band).
     */
    fun plateFormatFix(text: String): String {
        val s = normalize(text)
        if (s.length < 7) return s
        var best: Triple<Int, Int, String>? = null
        for (i in 0..s.length - 7) {
            for (pattern in PLATE_PATTERNS) {
                val fitted = fit(s.substring(i, i + 7), pattern) ?: continue
                val key = fitted.first to -i
                if (best == null || key.first < best.first || key.first == best.first && key.second < best.second) {
                    best = Triple(key.first, key.second, fitted.second)
                }
            }
        }
        return best?.third ?: s
    }

    private fun fit(window: String, pattern: String): Pair<Int, String>? {
        val out = StringBuilder()
        var cost = 0
        for ((ch, p) in window.zip(pattern)) {
            if (p == 'L') {
                when {
                    ch.isLetter() -> out.append(ch)
                    ch in DIGIT_TO_LETTER -> { out.append(DIGIT_TO_LETTER.getValue(ch)); cost++ }
                    else -> return null
                }
            } else {
                when {
                    ch.isDigit() -> out.append(ch)
                    ch in LETTER_TO_DIGIT -> { out.append(LETTER_TO_DIGIT.getValue(ch)); cost++ }
                    else -> return null
                }
            }
        }
        return cost to out.toString()
    }

    /** Variance of the Laplacian over [pixels] (packed RGB, row-major): higher is sharper. */
    fun laplacianVariance(pixels: IntArray, width: Int, height: Int): Float {
        val gray = FloatArray(width * height) { i ->
            val p = pixels[i]
            0.299f * (p shr 16 and 0xFF) + 0.587f * (p shr 8 and 0xFF) + 0.114f * (p and 0xFF)
        }
        var sum = 0.0
        var squares = 0.0
        var n = 0
        for (y in 1 until height - 1) for (x in 1 until width - 1) {
            val i = y * width + x
            val v = (gray[i - 1] + gray[i + 1] + gray[i - width] + gray[i + width] - 4 * gray[i]).toDouble()
            sum += v
            squares += v * v
            n++
        }
        return if (n == 0) 0f else (squares / n - (sum / n) * (sum / n)).toFloat()
    }

    fun editDistance(a: String, b: String): Int {
        if (a == b) return 0
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1)
            cur[0] = i
            for (j in 1..b.length) {
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            }
            prev = cur
        }
        return prev[b.length]
    }

    /** Minimum edit distance between [target] and any substring of [text] (semi-global alignment). */
    fun substringDistance(target: String, text: String): Int {
        if (target.isEmpty()) return 0
        var prev = IntArray(text.length + 1)
        for (i in 1..target.length) {
            val cur = IntArray(text.length + 1)
            cur[0] = i
            for (j in 1..text.length) {
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (target[i - 1] == text[j - 1]) 0 else 1)
            }
            prev = cur
        }
        return prev.min()
    }

    /** A plate read matches the expected plate only exactly after the format rules (see the class comment). */
    fun plateMatches(read: String, target: String): Boolean {
        val t = normalize(target)
        if (t.length < 6) return false
        val r = plateFormatFix(read)
        val f = plateFormatFix(t)
        return r == f || mercosulOf(r) == mercosulOf(f)
    }

    /**
     * The Mercosul form of an old Brazilian plate (LLLNNNN): the 5th character's digit d becomes letter A+d
     * (ABC1234 -> ABC1C34), as when a car is re-plated; a driver's profile may still show either form.
     */
    fun mercosulOf(plate: String): String =
        if (Regex("[A-Z]{3}[0-9]{4}").matches(plate)) plate.substring(0, 4) + ('A' + (plate[4] - '0')) + plate.substring(5) else plate

    /**
     * A bus sign mentions [target] (route number or destination words): route numbers must appear exactly as a
     * token; destination text within max(1, 15 %) edits of a substring, as scored in the bench.
     */
    fun busSignMatches(read: String, target: String): Boolean {
        val t = normalize(target)
        if (t.isEmpty()) return false
        val r = normalize(read)
        if (t.all { it.isDigit() } || t.length <= 4) {
            return Regex("[A-Z0-9]+").findAll(read.uppercase()).any { normalize(it.value) == t }
        }
        return substringDistance(t, r) <= maxOf(1, (0.15f * t.length).roundToInt())
    }

    /** A recognized line, where it sits in its crop (pixels) and the recognizer's confidence. */
    data class TextLine(
        val text: String, val top: Int, val bottom: Int, val left: Int, val right: Int, val confidence: Float = 1f,
    ) {
        val height: Int get() = bottom - top
        val centerY: Float get() = (top + bottom) / 2f
    }

    private val PLATE_TOKEN = Regex("^[A-Z]{3}[0-9][A-Z0-9][0-9]{2}$")

    private val PLATE = Regex("[A-Z]{3}[0-9][A-Z0-9][0-9]{2}")
    private val PLATE_WRITTEN = Regex("(?<![A-Z0-9])([A-Z]{3})[\\s·.-]?([0-9][A-Z0-9][0-9]{2})(?![A-Z0-9])")

    /**
     * A Brazilian plate (old LLLNNNN or Mercosul LLLNLNN), written ("ABC1D23", "ABC-1D23", "AYO·9034") or spelled out
     * in short pieces as speech recognition writes it ("A B C 1 D 2 3"). Pieces are never joined across longer words,
     * so "Receipt: R$ 23,90" is not a plate.
     */
    fun plateIn(text: String): String? {
        val upper = text.uppercase()
        PLATE_WRITTEN.find(upper)?.let { return it.groupValues[1] + it.groupValues[2] }
        val tokens = Regex("[A-Z0-9]+").findAll(upper).map { it.value }.toList()
        for (i in tokens.indices) {
            val joined = StringBuilder()
            for (j in i until tokens.size) {
                if (tokens[j].length > 3) break
                joined.append(tokens[j])
                if (joined.length >= 7) {
                    if (joined.length == 7 && PLATE.matches(joined)) return joined.toString()
                    break
                }
            }
        }
        return null
    }

    /** [token] (or two tokens joined, e.g. "AUK 6659") is a Brazilian plate, old or Mercosul. */
    fun looksLikePlate(token: String): Boolean = PLATE_TOKEN.matches(normalize(token))

    /** [text] with plate-like tokens (single or split in two, "AUK 6659" / "AUK-6659") removed. */
    fun withoutPlates(text: String): String {
        val tokens = text.trim().split(Regex("\\s+")).filter { it.isNotBlank() }.toMutableList()
        var i = 0
        while (i < tokens.size) {
            when {
                looksLikePlate(tokens[i]) -> tokens.removeAt(i)
                i + 1 < tokens.size && looksLikePlate(tokens[i] + tokens[i + 1]) -> { tokens.removeAt(i); tokens.removeAt(i) }
                else -> i++
            }
        }
        return tokens.joinToString(" ")
    }

    /** Words printed over a bus's doors, next to the destination sign: read with high confidence, never where it goes. */
    private val DOOR_WORDS = listOf(
        "ENTRADA", "SAIDA", "EMBARQUE", "DESEMBARQUE", "SALIDA", "ENTRANCE", "EXIT", "ENTREE", "SORTIE", "ENTRATA",
        "USCITA", "EINSTIEG", "AUSSTIEG",
    )

    /** [token] is a [DOOR_WORDS] label, long ones also with one letter misread ("ESTRADA", a road, is not). */
    private fun isDoorWord(token: String): Boolean {
        val word = normalize(token.uppercase().replace('Í', 'I').replace('É', 'E'))
        if (word == "ESTRADA") return false
        return DOOR_WORDS.any { it == word || it.length >= 7 && editDistance(it, word) <= 1 }
    }

    /** A bus's destination sign as read once, with the recognizer's confidence (mean over its characters). */
    data class SignRead(val text: String, val confidence: Float) {
        val key: String = normalize(text)
    }

    /**
     * The destination sign among the lines read on the top strip of a bus front, or null. Owner requirement
     * (2026-12-03): a blind rider needs where the bus goes, never its plate. Plates and door labels are removed, lines with fewer
     * than three letters on their own are dropped (stickers, stray digits), and the sign is the row of lines with
     * the tallest characters (LED destination displays are the biggest text up there; rows within 15 % of the
     * tallest count as ties and the top one wins). The
     * route number on the same row is kept ("216 CABRAL"); long words are spoken in title case ("216 Cabral").
     */
    fun busSignText(lines: List<TextLine>): String? = busSign(lines)?.text

    /** [busSignText] with its confidence. */
    fun busSign(lines: List<TextLine>): SignRead? {
        val cleaned = lines.mapNotNull { line ->
            val text = withoutPlates(line.text).split(' ').filterNot(::isDoorWord).joinToString(" ").trim(' ', '.', '-', '|', ':', '&', '\'', '"')
            text.takeIf { it.isNotBlank() }?.let { line.copy(text = it) }
        }
        val rows = mutableListOf<MutableList<TextLine>>()
        for (line in cleaned.sortedBy { it.centerY }) {
            val row = rows.lastOrNull()?.takeIf { r -> abs(r.first().centerY - line.centerY) <= 0.6f * maxOf(r.first().height, line.height) }
            if (row != null) row += line else rows += mutableListOf(line)
        }
        val signs = rows.filter { row -> row.sumOf { line -> line.text.count(Char::isLetter) } >= 3 }
        val tallest = signs.maxOfOrNull { row -> row.maxOf { it.height } } ?: return null
        val best = signs.filter { row -> row.maxOf { it.height } >= 0.85f * tallest }.minBy { row -> row.minOf { it.top } }
        val weights = best.map { normalize(it.text).length.coerceAtLeast(1) }
        val confidence = best.zip(weights) { line, weight -> line.confidence * weight }.sum() / weights.sum()
        return SignRead(spokenSign(best.sortedBy { it.left }.joinToString(" ") { it.text }), confidence)
    }

    /**
     * Two reads of the same sign ([SignRead.key]s): the same digits (another route number is another bus) and at most
     * max(1, 15 %) characters different.
     */
    fun sameSign(a: String, b: String): Boolean = a == b ||
        a.filter(Char::isDigit) == b.filter(Char::isDigit) &&
        editDistance(a, b) <= maxOf(1, (0.15f * maxOf(a.length, b.length)).roundToInt())

    /**
     * What to say for a bus after its newest read, or null for not yet: [reads] (oldest first) that agree with the
     * newest one ([sameSign]) are [minVotes], or the newest alone reaches [singleReadConfidence]. The wording with the
     * most confidence among them wins. Reads under [MIN_SIGN_CONFIDENCE] do not belong in [reads].
     */
    fun voteSign(reads: List<SignRead>, minVotes: Int = 2, singleReadConfidence: Float = Float.MAX_VALUE): SignRead? {
        val newest = reads.lastOrNull() ?: return null
        val agreeing = reads.filter { sameSign(it.key, newest.key) }
        if (agreeing.size < minVotes && newest.confidence < singleReadConfidence) return null
        val support = agreeing.groupBy { it.key }.mapValues { (_, same) -> same.sumOf { it.confidence.toDouble() } }
        return agreeing.maxWith(compareBy<SignRead> { support.getValue(it.key) }.thenBy { it.confidence })
    }

    /**
     * Reader bench 2026-12-22 (1,396 Curitiba bus photos as simulated 10-frame approaches): with this minimum, tolerant
     * votes and the sharpest waiting crop, 48 % of buses are announced right instead of 39 % at the same 5 % wrong; on
     * a phone that reads every third frame 36 % instead of 16 %.
     */
    const val MIN_SIGN_CONFIDENCE = 0.8f

    private val CONNECTORS = setOf("DO", "DA", "DE", "DOS", "DAS", "E", "VIA", "DEL", "LA", "EL", "Y", "DI")

    /**
     * "216 CAMPINA DO SIQUEIRA" -> "216 Campina do Siqueira": long upper-case words in title case and connectors in
     * lower case, so speech reads words instead of spelling them; short codes ("CIC", "H12") stay as they are.
     */
    fun spokenSign(text: String): String = Regex("\\p{L}+").replace(
        // "216.CABRAL" / "CIC/CABRAL": separators read aloud as "point" or "slash"; a pause reads the sign.
        text.replace(Regex("\\s*/\\s*"), ", ").replace(Regex("[.·•_|]+"), " ").replace(Regex("\\s+"), " ").trim(),
    ) { m ->
        val word = m.value
        when {
            word.any(Char::isLowerCase) -> word
            word in CONNECTORS -> word.lowercase()
            word.length >= 4 -> word.lowercase().replaceFirstChar { it.titlecase() }
            else -> word
        }
    }
}
