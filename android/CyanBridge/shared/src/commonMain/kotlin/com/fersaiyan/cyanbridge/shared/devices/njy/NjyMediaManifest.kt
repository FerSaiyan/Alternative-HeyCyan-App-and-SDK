package com.fersaiyan.cyanbridge.shared.devices.njy

enum class NjyMediaKind { PHOTO, VIDEO, AUDIO }

/** The media file list the glasses serve over HTTP once Wi-Fi Direct is up. */
object NjyMediaManifest {
    /** Listing of the files left on the glasses, relative to the media URL they report. */
    const val FILE_NAME = "media.config"

    private val KIND_BY_EXTENSION = mapOf(
        "jpg" to NjyMediaKind.PHOTO,
        "jpeg" to NjyMediaKind.PHOTO,
        "png" to NjyMediaKind.PHOTO,
        "mp4" to NjyMediaKind.VIDEO,
        "mov" to NjyMediaKind.VIDEO,
        "opus" to NjyMediaKind.AUDIO,
        "ogg" to NjyMediaKind.AUDIO,
        "wav" to NjyMediaKind.AUDIO,
        "mp3" to NjyMediaKind.AUDIO,
        "aac" to NjyMediaKind.AUDIO,
        "m4a" to NjyMediaKind.AUDIO,
    )

    private val MEDIA_FILE_NAME = Regex(
        """[A-Za-z0-9_\-]+\.(?:${KIND_BY_EXTENSION.keys.joinToString("|")})(?![A-Za-z0-9])""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * The media file names in [body], in order and without repeats. Names are picked out wherever they appear, so
     * a plain list (one per line), a JSON array and an HTML directory index all work.
     */
    fun fileNames(body: String): List<String> = MEDIA_FILE_NAME.findAll(body).map { it.value }.distinct().toList()

    fun kindOf(fileName: String): NjyMediaKind? = KIND_BY_EXTENSION[fileName.substringAfterLast('.', "").lowercase()]
}
