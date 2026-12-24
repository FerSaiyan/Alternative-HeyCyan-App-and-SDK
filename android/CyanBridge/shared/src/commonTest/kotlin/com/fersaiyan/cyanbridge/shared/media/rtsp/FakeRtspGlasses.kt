package com.fersaiyan.cyanbridge.shared.media.rtsp

import kotlinx.coroutines.channels.Channel

/** One family's RTSP server, with the ways it differs from the standard. Bytes reach the client in [chunk]-sized pieces. */
internal class FakeRtspGlasses(
    private val sdp: String,
    private val public: String = "OPTIONS, DESCRIBE, SETUP, TEARDOWN, PLAY",
    private val contentBase: String? = null,
    /** The only track address the server knows; anything else is a 404. */
    private val trackUrl: String,
    private val requiredRange: String? = null,
    private val onPlay: List<ByteArray> = emptyList(),
    private val mediaBeforePlayReply: List<ByteArray> = emptyList(),
    private val knowsGetParameter: Boolean = true,
    private val chunk: Int = Int.MAX_VALUE,
    private val answersTeardown: Boolean = true,
    /** HeyCyan glasses that answer the live video control (`GET_PARAMETER *`); null: like stock firmware. */
    private val video: FakeVideoControl? = null,
) : RtspSocket {
    private val toClient = Channel<ByteArray>(Channel.UNLIMITED)
    val requests = mutableListOf<RtspMessage>()
    var connectedTo: Pair<String, Int>? = null
    var closed = false

    val methods: List<String> get() = requests.map { it.firstLine.substringBefore(' ') }

    override suspend fun connect(host: String, port: Int) {
        connectedTo = host to port
    }

    override suspend fun read(): ByteArray? = toClient.receiveCatching().getOrNull()

    override fun close() {
        closed = true
        toClient.close()
    }

    /** The glasses close the connection. */
    fun hangUp() {
        toClient.close()
    }

    fun send(bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            val end = minOf(bytes.size.toLong(), offset.toLong() + chunk).toInt()
            toClient.trySend(bytes.copyOfRange(offset, end))
            offset = end
        }
    }

    fun sendRtp(packet: ByteArray, channel: Int = 0) = send(interleaved(channel, packet))

    override suspend fun write(bytes: ByteArray) {
        val lines = bytes.decodeToString().trimEnd().split("\r\n")
        val request = RtspMessage(lines)
        requests += request
        val (method, url) = request.firstLine.split(' ')
        when (method) {
            "OPTIONS" -> reply(request, headers = listOf("Public: $public"))
            "DESCRIBE" -> reply(
                request,
                headers = listOfNotNull(contentBase?.let { "Content-Base: $it" }, "Content-Type: application/sdp"),
                body = sdp.encodeToByteArray(),
            )
            "SETUP" ->
                if (url != trackUrl) reply(request, "404 Not Found")
                else reply(request, headers = listOf("Transport: RTP/AVP/TCP;unicast;interleaved=0-1", "Session: 7A;timeout=60"))
            "PLAY" ->
                if (request.header("Range") != requiredRange) {
                    reply(request, "457 Invalid Range")
                } else {
                    mediaBeforePlayReply.forEach { send(it) }
                    reply(request, headers = listOf("Session: 7A"))
                    onPlay.forEach { send(it) }
                }
            "GET_PARAMETER" -> if (url == "*" && video != null) video.answer()?.let { reply(request, body = it) } else reply(request, if (knowsGetParameter) "200 OK" else "501 Not Implemented")
            "SET_PARAMETER" -> {
                video?.let { kotlinx.coroutines.delay(it.setTakesMs) }
                reply(request, video?.set(lines) ?: "501 Not Implemented")
            }
            else -> if (method != "TEARDOWN" || answersTeardown) reply(request)
        }
    }

    private fun reply(request: RtspMessage, status: String = "200 OK", headers: List<String> = emptyList(), body: ByteArray = byteArrayOf()) {
        val length = if (body.isEmpty()) emptyList() else listOf("Content-Length: ${body.size}")
        send(RtspMessage(listOf("RTSP/1.0 $status", "CSeq: ${request.header("CSeq")}") + headers + length, body).bytes())
    }
}

/** The state of the glasses' encoder, shared by their connections. */
internal class FakeVideoControl(var stream: LiveVideoProfile, private val refuses: Boolean = false, private val silent: Boolean = false, var busy: Int = 0, val setTakesMs: Long = 0) {
    fun answer(): ByteArray? =
        if (silent) null else "cb-livectl: 1\r\n".encodeToByteArray() + LiveVideoControl.requestBody(stream)

    fun set(lines: List<String>): String {
        if (busy-- > 0) return "503 Service Unavailable"
        if (refuses) return "451 Parameter Not Understood"
        fun value(name: String) = lines.first { it.startsWith("$name:") }.substringAfter(": ")
        val (width, height) = value("resolution").split('x').map(String::toInt)
        stream = LiveVideoProfile(width, height, value("fps").toInt(), value("bitrate").toInt(), value("gop").toInt())
        return "200 OK"
    }
}

internal fun interleaved(channel: Int, payload: ByteArray): ByteArray =
    byteArrayOf('$'.code.toByte(), channel.toByte(), (payload.size shr 8).toByte(), payload.size.toByte()) + payload

internal fun rtp(sequence: Int, timestamp: Long, payload: ByteArray, marker: Boolean = false): ByteArray = byteArrayOf(
    0x80.toByte(), (96 or (if (marker) 0x80 else 0)).toByte(), (sequence shr 8).toByte(), sequence.toByte(),
    (timestamp shr 24).toByte(), (timestamp shr 16).toByte(), (timestamp shr 8).toByte(), timestamp.toByte(), 0, 0, 0, 1,
) + payload

/** Parameter sets written by x264. */
internal object H264Samples {
    val SPS_640x360 = hex("6764001eacd940a02ff970110000030001000003003c0f162d96")
    val PPS = hex("68ebe3cb22c0")
    val SPS_1600x1200_BASELINE = hex("6742c028d90064025ec044000003000400000300f03c60c920")
    val SPS_1920x1080_CROPPED = hex("674d4028eca03c0113f2e022000003000200000300781e30632c")

    fun hex(text: String) = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    /** A slice of [size] bytes; the 0x88 is a slice header that starts at the first macroblock. */
    fun slice(keyframe: Boolean, size: Int = 40, fill: Int = 1): ByteArray = ByteArray(size) { fill.toByte() }.also {
        it[0] = if (keyframe) 0x65 else 0x41
        it[1] = 0x88.toByte()
    }

    fun fuA(nal: ByteArray, pieces: Int): List<ByteArray> {
        val body = nal.copyOfRange(1, nal.size)
        val step = (body.size + pieces - 1) / pieces
        return List(pieces) { i ->
            val flags = (if (i == 0) 0x80 else 0) or (if (i == pieces - 1) 0x40 else 0)
            byteArrayOf(((nal[0].toInt() and 0xE0) or 28).toByte(), (flags or (nal[0].toInt() and 0x1F)).toByte()) +
                body.copyOfRange(i * step, minOf(body.size, (i + 1) * step))
        }
    }

    fun stapA(vararg nals: ByteArray): ByteArray = nals.fold(byteArrayOf(24)) { all, nal ->
        all + byteArrayOf((nal.size shr 8).toByte(), nal.size.toByte()) + nal
    }
}
