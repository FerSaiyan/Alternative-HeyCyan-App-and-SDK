package com.fersaiyan.cyanbridge.shared.dailyfacts

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The JSON reading of Android's org.json (JSONTokener / JSONObject / JSONArray), for code ported from the Android app
 * that parses model output with it. Android's parser is lenient and the review protocol relies on that: unquoted
 * names and values, single quotes, `=`/`=>` and `;` separators, `//`, `/* */` and `#` comments, empty array slots as
 * null, a leading BOM. kotlinx.serialization's parser rejects most of these, so the tokenizer is ported as is.
 *
 * Values are String, Boolean, Int, Long, Double, [AndroidJsonObject], [AndroidJsonArray] or [AndroidJsonNull].
 */
internal object AndroidJson {
    /** `JSONObject(String)`: the first value of [text] must be an object; what follows it is ignored, as on Android. */
    fun parseObject(text: String): AndroidJsonObject {
        val value = Tokenizer(text).nextValue()
        return value as? AndroidJsonObject
            ?: throw IllegalArgumentException("Value $value cannot be converted to JSONObject")
    }

    /** The same value as a kotlinx element, for writing JSON back (stored maps, tests). */
    fun toJsonElement(value: Any): JsonElement = when (value) {
        is AndroidJsonObject -> JsonObject(value.entries.mapValues { toJsonElement(it.value) })
        is AndroidJsonArray -> JsonArray(value.values.map(::toJsonElement))
        is String -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        else -> JsonNull
    }

    /** Android `JSON.toString`: strings as they are, everything else through `String.valueOf`. */
    fun stringOf(value: Any?): String? = when (value) {
        null -> null
        is String -> value
        is AndroidJsonObject, is AndroidJsonArray -> toJsonElement(value).toString()
        else -> value.toString()
    }

    /** Android `JSON.toInteger`. */
    fun intOf(value: Any?): Int? = when (value) {
        is Int -> value
        is Long -> value.toInt()
        is Double -> value.toInt()
        is String -> value.trim().toDoubleOrNull()?.toInt()
        else -> null
    }

    private class Tokenizer(input: String) {
        private val text = if (input.startsWith("﻿")) input.substring(1) else input
        private var pos = 0

        fun nextValue(): Any = when (val c = nextCleanInternal()) {
            -1 -> fail("End of input")
            '{'.code -> readObject()
            '['.code -> readArray()
            '\''.code, '"'.code -> nextString(c.toChar())
            else -> {
                pos--
                readLiteral()
            }
        }

        private fun nextCleanInternal(): Int {
            while (pos < text.length) {
                val c = text[pos++]
                when (c) {
                    '\t', ' ', '\n', '\r' -> continue
                    '/' -> {
                        if (pos == text.length) return c.code
                        when (text[pos]) {
                            '*' -> {
                                pos++
                                val commentEnd = text.indexOf("*/", pos)
                                if (commentEnd == -1) fail("Unterminated comment")
                                pos = commentEnd + 2
                                continue
                            }
                            '/' -> {
                                pos++
                                skipToEndOfLine()
                                continue
                            }
                            else -> return c.code
                        }
                    }
                    '#' -> {
                        skipToEndOfLine()
                        continue
                    }
                    else -> return c.code
                }
            }
            return -1
        }

        private fun skipToEndOfLine() {
            while (pos < text.length) {
                val c = text[pos]
                if (c == '\r' || c == '\n') {
                    pos++
                    break
                }
                pos++
            }
        }

        private fun nextString(quote: Char): String {
            var builder: StringBuilder? = null
            var start = pos
            while (pos < text.length) {
                val c = text[pos++]
                if (c == quote) {
                    return if (builder == null) {
                        text.substring(start, pos - 1)
                    } else {
                        builder.append(text.substring(start, pos - 1))
                        builder.toString()
                    }
                }
                if (c == '\\') {
                    if (pos == text.length) fail("Unterminated escape sequence")
                    if (builder == null) builder = StringBuilder()
                    builder.append(text.substring(start, pos - 1))
                    builder.append(readEscapeCharacter())
                    start = pos
                }
            }
            fail("Unterminated string")
        }

        private fun readEscapeCharacter(): Char {
            val escaped = text[pos++]
            return when (escaped) {
                'u' -> {
                    if (pos + 4 > text.length) fail("Unterminated escape sequence")
                    val hex = text.substring(pos, pos + 4)
                    pos += 4
                    hex.toIntOrNull(16)?.toChar() ?: fail("Invalid escape sequence: $hex")
                }
                't' -> '\t'
                'b' -> '\b'
                'n' -> '\n'
                'r' -> '\r'
                'f' -> '\u000c'
                else -> escaped
            }
        }

        private fun readLiteral(): Any {
            val literal = nextToInternal("{}[]/\\:,=;# \t\u000c")
            if (literal.isEmpty()) fail("Expected literal value")
            if (literal.equals("null", ignoreCase = true)) return AndroidJsonNull
            if (literal.equals("true", ignoreCase = true)) return true
            if (literal.equals("false", ignoreCase = true)) return false
            if (literal.indexOf('.') == -1) {
                var base = 10
                var number = literal
                if (number.startsWith("0x") || number.startsWith("0X")) {
                    number = number.substring(2)
                    base = 16
                } else if (number.startsWith("0") && number.length > 1) {
                    number = number.substring(1)
                    base = 8
                }
                number.toLongOrNull(base)?.let { longValue ->
                    return if (longValue in Int.MIN_VALUE..Int.MAX_VALUE) longValue.toInt() else longValue
                }
            }
            literal.toDoubleOrNull()?.let { doubleValue ->
                // JSONObject.put / JSONArray.put reject these (JSON.checkDouble).
                if (doubleValue.isNaN() || doubleValue.isInfinite()) fail("Forbidden numeric value: $doubleValue")
                return doubleValue
            }
            return literal
        }

        private fun nextToInternal(excluded: String): String {
            val start = pos
            while (pos < text.length) {
                val c = text[pos]
                if (c == '\r' || c == '\n' || excluded.indexOf(c) != -1) return text.substring(start, pos)
                pos++
            }
            return text.substring(start)
        }

        private fun readObject(): AndroidJsonObject {
            val result = LinkedHashMap<String, Any>()
            val first = nextCleanInternal()
            if (first == '}'.code) {
                return AndroidJsonObject(result)
            } else if (first != -1) {
                pos--
            }
            while (true) {
                val name = nextValue()
                if (name !is String) {
                    if (name == AndroidJsonNull) fail("Names cannot be null")
                    fail("Names must be strings, but $name is not")
                }
                val separator = nextCleanInternal()
                if (separator != ':'.code && separator != '='.code) fail("Expected ':' after $name")
                if (pos < text.length && text[pos] == '>') pos++
                result[name] = nextValue()
                when (nextCleanInternal()) {
                    '}'.code -> return AndroidJsonObject(result)
                    ';'.code, ','.code -> continue
                    else -> fail("Unterminated object")
                }
            }
        }

        private fun readArray(): AndroidJsonArray {
            val result = ArrayList<Any>()
            var hasTrailingSeparator = false
            while (true) {
                when (nextCleanInternal()) {
                    -1 -> fail("Unterminated array")
                    ']'.code -> {
                        if (hasTrailingSeparator) result += AndroidJsonNull
                        return AndroidJsonArray(result)
                    }
                    ','.code, ';'.code -> {
                        // A separator without a value first means "null".
                        result += AndroidJsonNull
                        hasTrailingSeparator = true
                        continue
                    }
                    else -> pos--
                }
                result += nextValue()
                when (nextCleanInternal()) {
                    ']'.code -> return AndroidJsonArray(result)
                    ','.code, ';'.code -> {
                        hasTrailingSeparator = true
                        continue
                    }
                    else -> fail("Unterminated array")
                }
            }
        }

        private fun fail(message: String): Nothing = throw IllegalArgumentException("$message at character $pos")
    }
}

/** org.json's `JSONObject.NULL`. */
internal object AndroidJsonNull {
    override fun toString() = "null"
}

internal class AndroidJsonObject(val entries: LinkedHashMap<String, Any>) {
    fun opt(name: String): Any? = entries[name]

    fun optString(name: String, fallback: String = ""): String = AndroidJson.stringOf(opt(name)) ?: fallback

    fun optInt(name: String, fallback: Int): Int = AndroidJson.intOf(opt(name)) ?: fallback

    fun optArray(name: String): AndroidJsonArray? = opt(name) as? AndroidJsonArray

    fun optObject(name: String): AndroidJsonObject? = opt(name) as? AndroidJsonObject

    override fun toString(): String = AndroidJson.toJsonElement(this).toString()
}

internal class AndroidJsonArray(val values: List<Any>) {
    val length: Int get() = values.size

    /** `optString(index)`: "" past the end, "null" for a null slot, as on Android. */
    fun optString(index: Int, fallback: String = ""): String = AndroidJson.stringOf(values.getOrNull(index)) ?: fallback

    override fun toString(): String = AndroidJson.toJsonElement(this).toString()
}
