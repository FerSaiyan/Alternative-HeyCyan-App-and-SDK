package com.fersaiyan.cyanbridge.shared.media.rtsp

import com.fersaiyan.cyanbridge.shared.platform.platformElapsedRealtimeMillis
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** One TCP connection to the glasses. A platform implements it on the network the glasses are on. */
interface RtspSocket {
    /** Fails when the glasses cannot be reached; the caller limits the time. */
    suspend fun connect(host: String, port: Int)

    /** The next bytes, however many arrived; null once the glasses closed the connection. */
    suspend fun read(): ByteArray?

    suspend fun write(bytes: ByteArray)

    fun close()
}

/** The glasses refused or broke the RTSP conversation; [status] is their answer's code, when there was one. */
class RtspException(message: String, val status: Int? = null) : Exception(message)

/** How to talk to one family's RTSP server. */
data class RtspClientOptions(
    /** `Range` header of PLAY; null sends none. */
    val playRange: String? = null,
    /** Track addresses go under the stream path instead of being resolved like a web link. */
    val appendTrackControl: Boolean = false,
    val connectTimeoutMs: Long = 5_000L,
    val replyTimeoutMs: Long = 10_000L,
    val keepAliveMs: Long = 5_000L,
    /** No complete picture for this long ends the session. */
    val stallTimeoutMs: Long = 15_000L,
)

/**
 * Plays the video track of one RTSP stream over TCP: [open] runs OPTIONS, DESCRIBE, SETUP and PLAY, [play] reads
 * pictures until the stream breaks, [teardown] says goodbye. One client is one connection; after a failure the glasses
 * need a fresh one, because media already on the wire would be read as the next reply.
 */
class RtspClient(
    private val socket: RtspSocket,
    url: String,
    private val options: RtspClientOptions = RtspClientOptions(),
    private val log: (String) -> Unit = {},
    private val clock: () -> Long = ::platformElapsedRealtimeMillis,
) {
    private val endpoint = RtspEndpoint.parse(url)
    private val parser = RtspStreamParser()
    private var cseq = 0
    private var session: String? = null
    private var aggregateUrl = endpoint.url
    private var keepAliveMethod = "OPTIONS"
    private var videoChannel = 0
    private var depacketizer = H264Depacketizer()
    private var arrival = RtpArrivalStats("TCP", log, clock)

    /** Media that came before the PLAY reply, usually with the first keyframe. */
    private val early = ArrayDeque<Pair<Int, ByteArray>>()
    private val replies = ArrayDeque<RtspMessage>()

    /** Requests from the glasses, answered once the bytes at hand are parsed. */
    private val serverRequests = ArrayDeque<RtspMessage>()

    private val listener = object : RtspStreamParser.Listener {
        override fun onMessage(message: RtspMessage) {
            if (message.firstLine.startsWith("RTSP/")) replies += message else serverRequests += message
        }

        override fun onInterleaved(channel: Int, payload: ByteArray) {
            if (early.size < MAX_EARLY_PACKETS) early += channel to payload
        }
    }

    suspend fun open() {
        withTimeoutOrNull(options.connectTimeoutMs) {
            socket.connect(endpoint.host, endpoint.port)
            true
        } ?: throw RtspException("No connection to ${endpoint.host}:${endpoint.port} within ${options.connectTimeoutMs} ms")

        val methods = exchange("OPTIONS", endpoint.url).takeIf { it.isOk }?.header("Public").orEmpty()
        if (methods.contains(GET_PARAMETER, ignoreCase = true)) keepAliveMethod = GET_PARAMETER

        val describe = exchange("DESCRIBE", endpoint.url, "Accept: application/sdp").requireOk("DESCRIBE")
        val sdp = rtspAsciiString(describe.body)
        log("SDP: ${sdp.replace("\r", "").trim().replace("\n", " | ").take(MAX_LOGGED_SDP)}")
        val track = RtspVideoTrack.parse(sdp)
        depacketizer = H264Depacketizer(track.parameterSets)
        arrival = RtpArrivalStats("TCP", log, clock, clockRateHz = track.clockRate.toLong())
        val base = describe.header("Content-Base") ?: describe.header("Content-Location") ?: endpoint.url
        aggregateUrl = track.sessionControl?.takeIf { it != "*" && it.isNotEmpty() }
            ?.let { RtspTrackUrls.candidates(base, it, options.appendTrackControl).first() } ?: base

        setUp(RtspTrackUrls.candidates(base, track.control, options.appendTrackControl))

        val headers = listOfNotNull("Session: $session", options.playRange?.let { "Range: $it" })
        exchange("PLAY", aggregateUrl, *headers.toTypedArray()).requireOk("PLAY")
        if (early.isNotEmpty()) log("${early.size} packet(s) came before the PLAY reply")
    }

    private suspend fun setUp(urls: List<String>) {
        var reply: RtspMessage? = null
        for (url in urls) {
            reply = exchange("SETUP", url, "Transport: RTP/AVP/TCP;unicast;interleaved=0-1")
            if (reply.isOk) break
            log("no track at $url")
        }
        val accepted = checkNotNull(reply).requireOk("SETUP")
        val transport = accepted.header("Transport").orEmpty()
        val channel = INTERLEAVED.find(transport)?.groupValues?.get(1)?.toIntOrNull()
        if (channel == null && !transport.contains("TCP", ignoreCase = true)) {
            throw RtspException("The glasses do not send video over TCP: $transport")
        }
        videoChannel = channel ?: 0
        session = accepted.header("Session")?.substringBefore(';')?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw RtspException("The glasses sent no RTSP session")
    }

    /**
     * Hands every picture to [onPicture], from the first keyframe on. Returns when the glasses close the connection,
     * throws [RtspException] when the video stalls.
     */
    suspend fun play(onPicture: (H264AccessUnit) -> Unit): Unit = coroutineScope {
        var lastPictureAt = clock()
        val pictures = { unit: H264AccessUnit ->
            lastPictureAt = clock()
            onPicture(unit)
        }
        val keepAlive = launch {
            while (true) {
                delay(options.keepAliveMs)
                if (clock() - lastPictureAt >= options.stallTimeoutMs) {
                    throw RtspException(
                        "No video for ${options.stallTimeoutMs / 1000} s (lost ${depacketizer.lostPackets} packets, " +
                            "dropped ${depacketizer.droppedPictures} pictures)",
                    )
                }
                send(keepAliveMethod, aggregateUrl, listOfNotNull(session?.let { "Session: $it" }))
            }
        }
        while (true) {
            while (early.isNotEmpty()) {
                val (channel, payload) = early.removeFirst()
                if (channel != videoChannel) continue
                arrival.onPacket(payload)
                depacketizer.onPacket(payload, pictures)
            }
            while (replies.isNotEmpty()) onKeepAliveReply(replies.removeFirst())
            if (!receive()) break
        }
        keepAlive.cancel()
    }

    private fun onKeepAliveReply(reply: RtspMessage) {
        if (reply.isOk) return
        // Some servers list GET_PARAMETER and answer 501 to it.
        if (keepAliveMethod == GET_PARAMETER) keepAliveMethod = "OPTIONS"
        log("keep-alive answered ${reply.firstLine}")
    }

    /**
     * Ends the session and reads on until the glasses answered, so what ends their live mode next cannot overtake it.
     * Best effort and short: a broken link must not hold up the stop.
     */
    suspend fun teardown() {
        val id = session ?: return
        session = null
        runCatching { withTimeoutOrNull(TEARDOWN_TIMEOUT_MS) { exchange("TEARDOWN", aggregateUrl, "Session: $id") } }
    }

    fun close() = socket.close()

    private suspend fun exchange(method: String, url: String, vararg headers: String): RtspMessage {
        val sent = send(method, url, headers.toList())
        val reply = withTimeoutOrNull(options.replyTimeoutMs) {
            var found: RtspMessage? = null
            while (found == null) {
                val next = replies.removeFirstOrNull()
                if (next == null) {
                    if (!receive()) throw RtspException("The glasses closed the connection during $method")
                } else {
                    // A server that does not number its replies still answers in order.
                    val number = next.header("CSeq")?.trim()?.toIntOrNull()
                    if (number == null || number == sent) found = next
                }
            }
            found
        } ?: throw RtspException("No answer to $method within ${options.replyTimeoutMs} ms")
        log("$method $url: ${reply.firstLine}")
        return reply
    }

    private suspend fun send(method: String, url: String, headers: List<String>): Int {
        val number = ++cseq
        socket.write(RtspMessage(listOf("$method $url RTSP/1.0", "CSeq: $number", "User-Agent: CyanBridge") + headers).bytes())
        return number
    }

    /** Reads and parses once; false when the connection ended. */
    private suspend fun receive(): Boolean {
        val bytes = socket.read() ?: return false
        val skippedBefore = parser.skippedBytes
        parser.feed(bytes, listener)
        if (parser.skippedBytes != skippedBefore) log("cut-off packet: skipped ${parser.skippedBytes - skippedBefore} bytes")
        while (serverRequests.isNotEmpty()) {
            val request = serverRequests.removeFirst()
            socket.write(RtspMessage(listOf("RTSP/1.0 200 OK", "CSeq: ${request.header("CSeq") ?: "0"}")).bytes())
        }
        return true
    }

    private fun RtspMessage.requireOk(method: String): RtspMessage =
        if (isOk) this else throw RtspException("$method refused: $firstLine", status)

    private val RtspMessage.status: Int? get() = firstLine.split(' ').getOrNull(1)?.toIntOrNull()

    private companion object {
        const val GET_PARAMETER = "GET_PARAMETER"
        const val MAX_EARLY_PACKETS = 4_096
        const val MAX_LOGGED_SDP = 900
        const val TEARDOWN_TIMEOUT_MS = 250L
        val INTERLEAVED = Regex("interleaved=(\\d+)", RegexOption.IGNORE_CASE)
    }
}
