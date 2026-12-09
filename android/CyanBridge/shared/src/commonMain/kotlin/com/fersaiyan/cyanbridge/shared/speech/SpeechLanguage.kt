package com.fersaiyan.cyanbridge.shared.speech

/**
 * The language of a BCP 47 tag as Android's `Locale.forLanguageTag(tag).language` gives it, so the spoken texts of
 * both apps pick the same language: "pt-BR" -> "pt", "zh-Hans-CN" -> "zh", "PT" -> "pt"; an ill-formed tag ("pt_BR"),
 * "und", a private-use tag or an empty one -> "" (English texts). Java's old codes map to the new ones (iw -> he).
 */
fun speechLanguage(languageTag: String?): String {
    val first = languageTag?.substringBefore('-').orEmpty()
    if (first.length !in 2..8 || !first.all { it in 'a'..'z' || it in 'A'..'Z' }) return ""
    return when (val language = first.lowercase()) {
        "und" -> ""
        "iw" -> "he"
        "ji" -> "yi"
        "in" -> "id"
        else -> language
    }
}

/** Number of Unicode code points in [text] (a surrogate pair counts once), as `String.codePointCount` on the JVM. */
internal fun codePointCount(text: CharSequence): Int {
    var count = 0
    var i = 0
    while (i < text.length) {
        i += if (text[i].isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()) 2 else 1
        count++
    }
    return count
}

/** The char index [codePoints] code points into [text] (at most its length), as `offsetByCodePoints(0, n)`. */
internal fun offsetOfCodePoints(text: CharSequence, codePoints: Int): Int {
    var i = 0
    var n = 0
    while (i < text.length && n < codePoints) {
        i += if (text[i].isHighSurrogate() && i + 1 < text.length && text[i + 1].isLowSurrogate()) 2 else 1
        n++
    }
    return i
}
