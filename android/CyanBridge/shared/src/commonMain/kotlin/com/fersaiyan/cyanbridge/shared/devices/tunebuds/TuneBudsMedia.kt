package com.fersaiyan.cyanbridge.shared.devices.tunebuds

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

enum class TuneBudsMediaType {
    PHOTO,
    VIDEO,
    AUDIO,
}

data class TuneBudsMediaItem(
    val remoteName: String,
    val fileName: String,
    val type: TuneBudsMediaType,
) {
    /**
     * The name holds a date and time to the second, so no other file ever has it. The list says nothing else about a
     * file: other names may be used again after the glasses were emptied.
     */
    val hasUniqueName: Boolean get() = TIMESTAMP.containsMatchIn(fileName)

    private companion object {
        val TIMESTAMP = Regex("""20\d{12}""")
    }
}

/** The media list and addresses of the glasses' file server. */
object TuneBudsMedia {
    private val HEADER_LINE =
        Regex("^(Content-|Date:|Server:|Transfer-Encoding:|Connection:|Keep-Alive:|Accept|Cache-|Vary:|Set-Cookie:|Allow:)", RegexOption.IGNORE_CASE)
    private val json = Json { isLenient = true }

    fun manifestUrl(baseUrl: String): String = mediaUrl(baseUrl, "media.config")

    /** `media.config`: one name per line, or a JSON list of names or of objects with a `name`. */
    fun parseManifest(body: String): List<TuneBudsMediaItem> {
        // Legacy firmware can include an HTTP header block inside the actual body.
        val trimmed = body.lineSequence().filterNot { line ->
            val text = line.trim()
            text.startsWith("HTTP/", ignoreCase = true) || (text.contains(": ") && HEADER_LINE.containsMatchIn(text))
        }.joinToString("\n").trim()
        val names = runCatching {
            when {
                trimmed.startsWith("[") -> names(json.parseToJsonElement(trimmed))
                trimmed.startsWith("{") -> names((json.parseToJsonElement(trimmed) as? JsonObject)?.get("files"))
                else -> emptyList()
            }
        }.getOrDefault(emptyList()).ifEmpty {
            trimmed.lineSequence()
                .map(String::trim)
                .filter(String::isNotBlank)
                .toList()
        }
        return names.mapNotNull(::mediaItem).distinctBy { it.remoteName }
    }

    /** With a port (8080 when the glasses name none, as the vendor app does) and a closing slash. */
    fun normalizeBaseUrl(value: String): String {
        val url = requireNotNull(TuneBudsUrl.parse(value)?.takeIf { it.scheme == "http" || it.scheme == "https" }) {
            "TuneBuds returned an invalid media server address"
        }
        val path = url.path.ifEmpty { "/" }
        return "${url.scheme}://${url.host}:${url.port ?: 8080}" + (if (path.endsWith('/')) path else "$path/") +
            (url.query?.let { "?$it" } ?: "")
    }

    fun mediaUrl(baseUrl: String, remoteName: String): String {
        val base = normalizeBaseUrl(baseUrl)
        val query = base.indexOf('?').takeIf { it >= 0 }
        return base.substring(0, query ?: base.length) + encodePath(remoteName) + query?.let(base::substring).orEmpty()
    }

    private fun names(list: JsonElement?): List<String> = (list as? JsonArray).orEmpty().mapNotNull { entry ->
        when (entry) {
            is JsonPrimitive -> entry.content.takeIf { entry.isString }
            is JsonObject -> (entry["name"] as? JsonPrimitive)?.content?.takeIf(String::isNotBlank)
            else -> null
        }
    }

    private fun mediaItem(value: String): TuneBudsMediaItem? {
        val remote = value.trim().replace('\\', '/').trimStart('/')
        if (remote.isBlank() || remote.contains("../")) return null
        var fileName = remote.trimEnd('/').substringAfterLast('/')
        val lower = fileName.lowercase()
        val type = when {
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> TuneBudsMediaType.PHOTO
            lower.endsWith(".mp4") || lower.startsWith("video-") -> TuneBudsMediaType.VIDEO
            lower.endsWith(".opus") || lower.endsWith(".ogg") || lower.endsWith(".wav") -> TuneBudsMediaType.AUDIO
            else -> return null
        }
        if (type == TuneBudsMediaType.VIDEO && '.' !in fileName) fileName += ".mp4"
        return TuneBudsMediaItem(remote, fileName, type)
    }

    private fun encodePath(path: String): String = path.split('/')
        .filter(String::isNotBlank)
        .joinToString("/") { segment ->
            buildString {
                segment.encodeToByteArray().forEach { byte ->
                    val code = byte.toInt() and 0xFF
                    val char = code.toChar()
                    if (char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' || char in ".-*_") {
                        append(char)
                    } else {
                        append('%').append(code.toString(16).uppercase().padStart(2, '0'))
                    }
                }
            }
        }
}
