package com.fersaiyan.cyanbridge.shared.devices.eyevue

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

enum class EyevueWifiMode {
    /** The glasses' own hotspot. */
    AP,

    /** Wi-Fi Direct. */
    P2P,
}

enum class EyevueMediaType(val progressLabel: String) {
    PHOTO("photo"),
    VIDEO("video"),
    AUDIO("audio"),
}

/** How a model family (the project code of the 0x64 reply) serves its media and live video. */
data class EyevueMediaProfile(
    val mode: EyevueWifiMode,
    val baseIp: String,
    val project: String,
) {
    companion object {
        private const val HOTSPOT_IP = "192.168.1.254"

        fun fromProject(project: String?): EyevueMediaProfile {
            val normalized = project.orEmpty().uppercase()
            return when {
                "SK" in normalized -> EyevueMediaProfile(
                    mode = EyevueWifiMode.AP,
                    baseIp = HOTSPOT_IP,
                    project = project.orEmpty(),
                )
                "T" in normalized -> EyevueMediaProfile(
                    mode = EyevueWifiMode.AP,
                    baseIp = "192.168.169.1",
                    project = project.orEmpty(),
                )
                else -> EyevueMediaProfile(
                    mode = EyevueWifiMode.P2P,
                    baseIp = "192.168.49.207",
                    project = project.orEmpty(),
                )
            }
        }
    }

    val isTSeries: Boolean
        get() = mode == EyevueWifiMode.AP && baseIp == "192.168.169.1"

    val liveControlUrl: String?
        get() = if (isTSeries) null else "http://$baseIp/?custom=1&cmd=3001&par=1"

    val liveStreamUrl: String
        get() = if (isTSeries) "rtsp://$baseIp/h264" else "rtsp://$baseIp/xxx.mov"

    val manifestUrl: String
        get() = if (isTSeries) "http://$baseIp/app/getfilelist" else "http://$baseIp/?custom=1&cmd=3015"

    /** The same glasses on their own hotspot, for phones that cannot use Wi-Fi Direct (iPhone). */
    fun onHotspot(): EyevueMediaProfile =
        if (mode == EyevueWifiMode.AP) this else copy(mode = EyevueWifiMode.AP, baseIp = HOTSPOT_IP)

    fun mediaUrl(item: EyevueMediaItem): String {
        val path = item.remoteName.trimStart('/')
        val relative = if (isTSeries || path.startsWith("DCIM/", ignoreCase = true)) path else "DCIM/100HUNTI/$path"
        return "http://$baseIp/${encodePath(relative)}"
    }

    fun parseManifest(body: String): EyevueManifest =
        if (isTSeries) EyevueManifest.parseJson(body) else EyevueManifest.parseXml(body)

    private fun encodePath(path: String): String = path.split('/')
        .filter { it.isNotBlank() }
        .joinToString("/") { segment ->
            buildString {
                segment.encodeToByteArray().forEach { byte ->
                    val code = byte.toInt() and 0xFF
                    val char = code.toChar()
                    if (code < 0x80 && (char.isLetterOrDigit() || char in ".-*_")) {
                        append(char)
                    } else {
                        append('%').append(code.toString(16).uppercase().padStart(2, '0'))
                    }
                }
            }
        }
}

data class EyevueMediaItem(
    val remoteName: String,
    val fileName: String,
    val type: EyevueMediaType,
    val sizeBytes: Long = -1L,
    val timecode: Long = 0L,
) {
    /**
     * The glasses number their files and may start again at 1 after they were emptied, so a name alone can stand for
     * two different photos. Null when the list has neither size nor time: such a file never counts as already copied.
     */
    val identity: String?
        get() = if (sizeBytes > 0L || timecode > 0L) "eyevue|$remoteName|$sizeBytes|$timecode" else null

    /** A file name on the phone that two different files never share. */
    fun localFileName(): String {
        val safe = fileName.map { if (it.isLetterOrDigit() || it in "._-") it else '_' }.joinToString("").trimStart('.')
        val base = safe.substringBeforeLast('.').ifEmpty { "file" }
        val extension = safe.substringAfterLast('.', "")
        return "${captureStamp() ?: "t$timecode"}_${base}_$sizeBytes" + if (extension.isEmpty()) "" else ".$extension"
    }

    /** `yyyyMMddHHmmss` of the list's time: written like that by some models, a packed FAT date and time by others. */
    fun captureStamp(): String? {
        val digits = timecode.toString()
        if (digits.length == 14 && digits.startsWith("20")) return digits
        if (timecode !in 1L..0xFFFF_FFFFL) return null
        val year = (timecode shr 25 and 0x7F) + 1980
        val month = timecode shr 21 and 0x0F
        val day = timecode shr 16 and 0x1F
        val hour = timecode shr 11 and 0x1F
        val minute = timecode shr 5 and 0x3F
        val second = (timecode and 0x1F) * 2
        if (month !in 1..12 || day !in 1..31 || hour > 23 || minute > 59 || second > 59) return null
        return "$year" + listOf(month, day, hour, minute, second).joinToString("") { it.toString().padStart(2, '0') }
    }
}

/** The glasses' media list. [notListed]: entries that are not in [items] (other file types, a repeated name). */
class EyevueManifest(val items: List<EyevueMediaItem>, val notListed: List<String>) {
    companion object {
        private val FILE = Regex("<File(?:\\s[^>]*)?>([\\s\\S]*?)</File\\s*>", RegexOption.IGNORE_CASE)
        private val FILE_START = Regex("<File(?:\\s[^>]*)?>", RegexOption.IGNORE_CASE)
        private val ROOT = Regex("<([A-Za-z_][\\w.-]*)[^>]*>")

        /** Fails on a list that was cut off: the missing files would otherwise look like files that do not exist. */
        fun parseXml(body: String): EyevueManifest {
            val text = body.trim { it.isWhitespace() || it == '\u0000' || it == '﻿' }
            val root = ROOT.find(text) ?: throw IllegalStateException("The glasses sent no media list")
            val closed = root.value.endsWith("/>") || text.endsWith("</${root.groupValues[1]}>")
            val files = FILE.findAll(text).toList()
            check(closed && files.size == FILE_START.findAll(text).count()) { "The glasses' media list is incomplete" }
            return of(
                files.map { file ->
                    val fields = file.groupValues[1]
                    Entry(
                        name = field(fields, "NAME").orEmpty(),
                        size = field(fields, "SIZE")?.toLongOrNull() ?: -1L,
                        timecode = field(fields, "TIMECODE")?.toLongOrNull() ?: 0L,
                    )
                },
            )
        }

        fun parseJson(body: String): EyevueManifest {
            val root = Json.parseToJsonElement(body) as? JsonObject
                ?: throw IllegalStateException("The glasses sent no media list")
            val entries = (root["info"] as? JsonArray).orEmpty()
                .flatMap { group -> ((group as? JsonObject)?.get("files") as? JsonArray).orEmpty() }
                .mapNotNull { it as? JsonObject }
                .map { file ->
                    fun text(key: String) = (file[key] as? JsonPrimitive)?.contentOrNull
                    Entry(
                        name = text("name").orEmpty(),
                        size = text("size")?.toDoubleOrNull()?.toLong() ?: -1L,
                        timecode = text("createtimestr")?.toLongOrNull() ?: 0L,
                    )
                }
            return of(entries)
        }

        private class Entry(val name: String, val size: Long, val timecode: Long)

        private fun of(entries: List<Entry>): EyevueManifest {
            val items = LinkedHashMap<String, EyevueMediaItem>()
            val others = mutableListOf<String>()
            entries.forEach { entry ->
                val remote = normalizeRemoteName(entry.name)
                val item = mediaItem(remote, entry.size, entry.timecode)
                if (item == null || remote in items) others += remote else items[remote] = item
            }
            return EyevueManifest(items.values.toList(), others)
        }

        private fun field(fields: String, tag: String): String? =
            Regex("<$tag>([^<]*)</$tag>").find(fields)?.groupValues?.get(1)?.trim()
                ?.replace("&lt;", "<")?.replace("&gt;", ">")?.replace("&quot;", "\"")?.replace("&apos;", "'")
                ?.replace("&amp;", "&")

        private fun mediaItem(remoteName: String, sizeBytes: Long, timecode: Long): EyevueMediaItem? {
            if (remoteName.isBlank()) return null
            val fileName = remoteName.substringAfterLast('/')
            val lower = fileName.lowercase()
            val type = when {
                lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> EyevueMediaType.PHOTO
                lower.endsWith(".mp4") -> EyevueMediaType.VIDEO
                lower.endsWith(".opus") || lower.endsWith(".ogg") || lower.endsWith(".wav") -> EyevueMediaType.AUDIO
                else -> return null
            }
            return EyevueMediaItem(remoteName, fileName, type, sizeBytes, timecode)
        }

        private fun normalizeRemoteName(value: String): String = value
            .trim()
            .replace('\\', '/')
            .replace(Regex("^[A-Za-z]:/"), "")
            .trimStart('/')
    }
}
