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

    /** A recognized line and where it sits in its crop, in pixels. */
    data class TextLine(val text: String, val top: Int, val bottom: Int, val left: Int, val right: Int) {
        val height: Int get() = bottom - top
        val centerY: Float get() = (top + bottom) / 2f
    }

    private val PLATE_TOKEN = Regex("^[A-Z]{3}[0-9][A-Z0-9][0-9]{2}$")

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

    /**
     * The destination sign among the lines read on the top strip of a bus front, or null. Owner requirement
     * (2026-12-03): a blind rider needs where the bus goes, never its plate. Plates are removed, lines with fewer
     * than three letters on their own are dropped (stickers, stray digits), and the sign is the row of lines with
     * the tallest characters (LED destination displays are the biggest text up there; rows within 15 % of the
     * tallest count as ties and the top one wins). The
     * route number on the same row is kept ("216 CABRAL"); long words are spoken in title case ("216 Cabral").
     */
    fun busSignText(lines: List<TextLine>): String? {
        val cleaned = lines.mapNotNull { line ->
            val text = withoutPlates(line.text).trim(' ', '.', '-', '|', ':', '&', '\'', '"')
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
        return spokenSign(best.sortedBy { it.left }.joinToString(" ") { it.text })
    }

    /**
     * The bus as the wearer will recognize it once [read] matched [target]: the wearer's own words for the
     * destination (OCR may read "216CABAL" for "216 CABRAL") with the route number from the sign in front, or the
     * route number alone when that was the target.
     */
    fun matchedBusName(read: String, target: String): String {
        val route = Regex("(?<![A-Z0-9])[A-Z]?\\d{2,4}(?:[A-Z](?![A-Z]))?(?![0-9])").find(read.uppercase())?.value
        val words = spokenSign(target.trim())
        return when {
            normalize(target).all { it.isDigit() } -> normalize(target)
            route != null -> "$route $words"
            else -> words
        }
    }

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

    /** Majority read over the last frames: returns the read seen at least [minVotes] times, if any. */
    fun vote(reads: List<String>, minVotes: Int = 2): String? =
        reads.filter { it.isNotBlank() }.groupingBy { it }.eachCount().entries
            .filter { it.value >= minVotes }.maxByOrNull { it.value }?.key
}
