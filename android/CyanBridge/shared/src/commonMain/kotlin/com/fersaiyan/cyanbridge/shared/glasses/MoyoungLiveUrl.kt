package com.fersaiyan.cyanbridge.shared.glasses

/**
 * The address MoYoung glasses give for their live video. The SDKs add a slash to what the glasses sent, and a video server
 * may know only one of the two spellings.
 */
object MoyoungLiveUrl {
    /** [url] without and with the last slash; null when it is not an RTSP address. */
    fun candidates(url: String): List<String>? {
        val address = url.trim()
        if (!address.startsWith("rtsp://", ignoreCase = true) || address.length <= "rtsp://".length) return null
        val plain = address.trimEnd('/')
        // Without a path the slash is the path.
        return if ('/' in plain.substringAfter("://")) listOf(plain, "$plain/") else listOf("$plain/")
    }
}
