package com.fersaiyan.cyanbridge.shared.media

import com.fersaiyan.cyanbridge.shared.glasses.AqcHotspotProtocol
import com.fersaiyan.cyanbridge.shared.platform.platformElapsedRealtimeMillis
import kotlinx.coroutines.delay

/** A file the glasses list: its local [name] (last path segment) and where to download it. */
data class GlassesMediaEntry(val name: String, val url: String)

/** One HTTP answer for the listing: [code] -1 with an [error] when no response came at all. */
internal class GlassesHttpAnswer(val code: Int, val body: String = "", val error: String? = null) {
    val isSuccessful: Boolean get() = code in 200..299
}

/** The media file types the glasses store, as Android's HeyCyanHotspotSync.mediaFile classifies them. */
internal object GlassesMediaTypes {
    private val IMAGE = setOf("jpg", "jpeg", "png", "heic")
    private val VIDEO = setOf("mp4", "mov", "m4v")
    private val AUDIO = setOf("opus", "ogg", "wav", "mp3", "aac", "m4a")

    private fun extension(name: String): String = name.substringAfterLast('.', "").lowercase()

    fun isImage(name: String): Boolean = extension(name) in IMAGE
    fun isVideo(name: String): Boolean = extension(name) in VIDEO
    fun isAudio(name: String): Boolean = extension(name) in AUDIO
    fun isMedia(name: String): Boolean = isImage(name) || isVideo(name) || isAudio(name)

    fun mimeType(name: String): String = when (extension(name)) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "heic" -> "image/heic"
        "mp4" -> "video/mp4"
        "mov" -> "video/quicktime"
        "m4v" -> "video/x-m4v"
        // The glasses' bare Opus packets are wrapped in Ogg on download (OggOpusWrapper).
        "opus", "ogg" -> "audio/ogg"
        "wav" -> "audio/wav"
        "mp3" -> "audio/mpeg"
        "aac" -> "audio/aac"
        "m4a" -> "audio/mp4"
        else -> "application/octet-stream"
    }
}

/**
 * The glasses' media list over their hotspot (Android: HeyCyanHotspotSync.listMedia). AQC firmware serves
 * `vf_list.txt` JSON ([AqcHotspotProtocol.fileListUrl]); HeyCyan Wi-Fi firmware answers that with 400/404/500 and
 * serves the classic `media.config` name list instead. The server may need a moment after the join, so the list is
 * asked for every [RETRY_MS] for up to [TIMEOUT_MS].
 */
internal object GlassesMediaListing {
    const val TIMEOUT_MS = 30_000L
    const val RETRY_MS = 2_000L

    /** `192.168.31.1` from `192.168.31.1`, `http://192.168.31.1/` or `http://192.168.31.1:80`. */
    fun host(glassesIpAddress: String): String =
        glassesIpAddress.trim().removePrefix("http://").removePrefix("https://").substringBefore('/').removeSuffix(":80")

    fun mediaConfigUrl(host: String): String = "http://$host/files/media.config"

    fun heyCyanFileUrl(host: String, name: String): String = "http://$host/files/${name.encodePathSegment()}"

    /**
     * The files listed by the glasses at [glassesIpAddress]; throws [IllegalStateException] with a readable message
     * when no list came within [timeoutMs] or the AQC list cannot be read.
     */
    suspend fun list(
        glassesIpAddress: String,
        fetch: suspend (url: String) -> GlassesHttpAnswer,
        timeoutMs: Long = TIMEOUT_MS,
        retryMs: Long = RETRY_MS,
        now: () -> Long = ::platformElapsedRealtimeMillis,
        pause: suspend (Long) -> Unit = { delay(it) },
    ): List<GlassesMediaEntry> {
        val host = host(glassesIpAddress)
        val startedAt = now()
        var lastError = "no answer"
        while (true) {
            val aqc = fetch(AqcHotspotProtocol.fileListUrl(host))
            if (aqc.isSuccessful) {
                val paths = AqcHotspotProtocol.parseFileList(aqc.body)
                    ?: throw IllegalStateException("The glasses sent a media list CyanBridge cannot read.")
                return fromAqcPaths(host, paths)
            }
            if (aqc.code > 0) {
                val heyCyan = fetch(mediaConfigUrl(host))
                if (heyCyan.isSuccessful) return fromMediaConfig(host, heyCyan.body)
                lastError = "no media list (vf_list.txt HTTP ${aqc.code}, media.config ${heyCyan.error ?: "HTTP ${heyCyan.code}"})"
            } else {
                lastError = aqc.error ?: "no answer"
            }
            if (now() - startedAt + retryMs > timeoutMs) break
            pause(retryMs)
        }
        throw IllegalStateException("The glasses hotspot did not serve the media list ($lastError).")
    }

    /** AQC `vf_list.txt` paths: each file is named by its last path segment (Android names them the same way). */
    fun fromAqcPaths(host: String, paths: List<String>): List<GlassesMediaEntry> =
        paths.mapNotNull { path ->
            val name = path.trim().trimEnd('/').substringAfterLast('/')
            if (!isSafeName(name) || !GlassesMediaTypes.isMedia(name)) return@mapNotNull null
            val encodedPath = path.trim().trimStart('/').split('/').joinToString("/") { it.encodePathSegment() }
            GlassesMediaEntry(name, AqcHotspotProtocol.fileUrl(host, encodedPath))
        }.distinctBy { it.name }

    /** HeyCyan `media.config`: one name per line ([GlassesMediaList.parse]), each under `/files/`. */
    fun fromMediaConfig(host: String, body: String): List<GlassesMediaEntry> =
        GlassesMediaList.parse(body)
            .filter(GlassesMediaTypes::isMedia)
            .map { name -> GlassesMediaEntry(name, heyCyanFileUrl(host, name)) }

    private fun isSafeName(name: String): Boolean =
        name.isNotEmpty() && name != "." && name != ".." && !name.contains('\\') && !name.contains("..")
}

internal fun String.encodePathSegment(): String = buildString(length) {
    for (character in this@encodePathSegment) {
        when (character) {
            ' ' -> append("%20")
            '#' -> append("%23")
            '?' -> append("%3F")
            '%' -> append("%25")
            else -> append(character)
        }
    }
}
