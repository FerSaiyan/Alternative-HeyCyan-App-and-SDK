package com.fersaiyan.cyanbridge.shared.media.rtsp

/** The first H.264 track of a DESCRIBE answer. The other tracks (sound) are never set up. */
internal data class RtspVideoTrack(
    val control: String?,
    /** The whole presentation's own control address, when it has one. */
    val sessionControl: String?,
    val clockRate: Int,
    /** SPS and PPS from the SDP; empty when the camera only sends them inside the stream. */
    val parameterSets: List<ByteArray>,
) {
    companion object {
        fun parse(sdp: String): RtspVideoTrack {
            var sessionControl: String? = null
            val media = mutableListOf<MutableList<String>>()
            sdp.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.forEach { line ->
                when {
                    line.startsWith("m=") -> media += mutableListOf(line)
                    media.isNotEmpty() -> media.last() += line
                    line.startsWith(CONTROL) -> sessionControl = line.removePrefix(CONTROL).trim()
                }
            }
            val video = media.firstOrNull { it.first().startsWith("m=video") }
                ?: throw RtspFormatException("The stream has no video track")
            val rtpmap = video.firstOrNull { it.startsWith("a=rtpmap:") }?.substringAfter(' ')?.trim()
            val codec = rtpmap?.substringBefore('/')
            if (codec != null && !codec.equals("H264", ignoreCase = true)) {
                throw RtspFormatException("Unsupported video format: $codec")
            }
            return RtspVideoTrack(
                control = video.firstOrNull { it.startsWith(CONTROL) }?.removePrefix(CONTROL)?.trim(),
                sessionControl = sessionControl,
                clockRate = rtpmap?.substringAfter('/', "")?.toIntOrNull()?.takeIf { it > 0 } ?: 90_000,
                parameterSets = video.firstOrNull { it.startsWith("a=fmtp:") }?.let(::sprop).orEmpty(),
            )
        }

        private fun sprop(fmtp: String): List<ByteArray> {
            val value = fmtp.substringAfter("sprop-parameter-sets=", "").substringBefore(';').trim()
            return value.split(',').mapNotNull { H264ParameterSets.decodeBase64(it.trim()) }
        }

        private const val CONTROL = "a=control:"
    }
}
