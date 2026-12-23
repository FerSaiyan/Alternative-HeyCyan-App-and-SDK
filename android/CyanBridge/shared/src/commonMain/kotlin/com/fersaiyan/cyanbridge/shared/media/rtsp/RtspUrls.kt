package com.fersaiyan.cyanbridge.shared.media.rtsp

/** The parts of an `rtsp://host[:port]/path` address the client connects with. */
internal data class RtspEndpoint(val host: String, val port: Int, val url: String) {
    companion object {
        const val DEFAULT_PORT = 554

        fun parse(url: String): RtspEndpoint {
            val trimmed = url.trim()
            if (!trimmed.startsWith(SCHEME, ignoreCase = true)) throw RtspFormatException("Not an RTSP address: $trimmed")
            val authority = trimmed.substring(SCHEME.length).substringBefore('/').substringBefore('?').substringAfterLast('@')
            val host = authority.substringBefore(':')
            val port = if (':' in authority) authority.substringAfter(':').toIntOrNull() else DEFAULT_PORT
            if (host.isEmpty() || port == null || port !in 1..65_535) throw RtspFormatException("Invalid RTSP address: $trimmed")
            return RtspEndpoint(host, port, trimmed)
        }
    }
}

private const val SCHEME = "rtsp://"

internal object RtspTrackUrls {
    /** Under the stream path, as VLC and ffmpeg build it: `rtsp://host/h264` + `track0` = `rtsp://host/h264/track0`. */
    fun append(base: String, control: String): String =
        if (isAbsolute(control)) control else base.substringBefore('?').trimEnd('/') + "/" + control.trimStart('/')

    /** Like a link on a web page (RFC 3986): `rtsp://host/h264` + `track0` = `rtsp://host/track0`. */
    fun resolve(base: String, control: String): String {
        if (isAbsolute(control)) return control
        val withoutQuery = base.substringBefore('?')
        val pathStart = withoutQuery.indexOf('/', SCHEME.length)
        val host = if (pathStart < 0) withoutQuery else withoutQuery.substring(0, pathStart)
        if (control.startsWith("/")) return host + control
        val directory = if (pathStart < 0) "/" else withoutQuery.substring(pathStart).substringBeforeLast('/') + "/"
        return host + directory + control
    }

    /**
     * The addresses to try for a track's SETUP, best first. The other form follows because servers answer 404 to the
     * one they do not expect. A track without a control address is set up at the stream's own.
     */
    fun candidates(base: String, control: String?, append: Boolean): List<String> {
        val value = control?.trim().orEmpty()
        if (value.isEmpty() || value == "*") return listOf(base)
        val forms = listOf(append(base, value), resolve(base, value))
        return (if (append) forms else forms.reversed()).distinct()
    }

    private fun isAbsolute(control: String) = control.startsWith(SCHEME, ignoreCase = true)
}
