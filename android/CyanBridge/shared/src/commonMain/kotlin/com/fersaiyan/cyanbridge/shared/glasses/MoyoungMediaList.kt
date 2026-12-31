package com.fersaiyan.cyanbridge.shared.glasses

/** A file MoYoung glasses list as [path], under a [name] that is safe to store. */
data class MoyoungMediaFile(val name: String, val url: String, val path: String = name) {
    /**
     * The name carries a date and time, so the same name is the same file. Others (a counter that starts again after a
     * reset) must be downloaded to know.
     */
    val isUniquelyNamed: Boolean get() = name.count(Char::isDigit) >= 10

    /**
     * The same file under an address the glasses do not recognise as the listed one: they send it but keep it in their
     * list. Glasses that refuse it answer with an error.
     */
    val keepUrl: String
        get() = path.count { it == '/' }.let { depth ->
            var slash = url.length
            repeat(depth + 1) { slash = url.lastIndexOf('/', slash - 1) }
            url.substring(0, slash) + "/" + url.substring(slash)
        }
}

/** Recordings of MoYoung glasses that are bare sound (16 kHz mono, 16 bits, as MoYoung's own app plays them). */
object MoyoungRawAudio {
    fun isRaw(name: String): Boolean = name.endsWith(".pcm", ignoreCase = true)

    /** The name such a recording gets once it has a WAV header. */
    fun wavName(name: String): String = name.dropLast(".pcm".length) + ".wav"
}

/** The media list of MoYoung glasses: `media.config` under the address they report, one file name per line. */
object MoyoungMediaList {
    fun configUrl(baseUrl: String): String = baseUrl.trimEnd('/') + "/media.config"

    fun parse(baseUrl: String, config: String): List<MoyoungMediaFile> = config.lineSequence()
        .map { it.trim().trim('/') }
        .filter { path -> path.isNotEmpty() && path.split('/').none { it.isEmpty() || it == "." || it == ".." } && '\\' !in path }
        .map { path ->
            val url = baseUrl.trimEnd('/') + "/" + path.split('/').joinToString("/", transform = ::encode)
            MoyoungMediaFile(path.substringAfterLast('/'), url, path)
        }
        .distinctBy { it.url }
        .toList()

    private fun encode(segment: String): String = buildString {
        for (byte in segment.encodeToByteArray()) {
            val value = byte.toInt() and 0xFF
            val char = value.toChar()
            if (char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' || char in "-._~") {
                append(char)
            } else {
                append('%').append(value.toString(16).uppercase().padStart(2, '0'))
            }
        }
    }
}
