package com.fersaiyan.cyanbridge.media.rtsp

import com.fersaiyan.cyanbridge.shared.media.rtsp.RtpArrivalStats
import com.fersaiyan.cyanbridge.shared.media.rtsp.RtspDescription
import com.fersaiyan.cyanbridge.shared.media.rtsp.RtspMessage
import com.fersaiyan.cyanbridge.shared.media.rtsp.RtspTrack
import kotlinx.coroutines.delay
import java.io.IOException
import java.net.BindException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * One glasses RTSP session, shared by independent loopback clients. Both RTP
 * tracks are preserved. Client control/RTCP never tears down the glasses session.
 * Network reads have one owner; slow viewers have bounded, independent writers.
 */
internal class GlassesRtspRelay(
    private val upstreamHost: String,
    private val upstreamPort: Int,
    private val streamPath: String = "/xxx.mov",
    private val log: (String) -> Unit = {},
    private val listenPort: Int = PORT,
    // EyeVue requires a zero-based PLAY range. HeyCyan uses ordinary live PLAY.
    private val upstreamPlayRange: String? = "npt=0.000-",
    /**
     * Set up only the video track at the glasses. Their audio track is never requested, so the
     * camera chip does less work and the stream carries less data; voice comes from the
     * Bluetooth microphone instead.
     */
    private val videoOnly: Boolean = false,
    /**
     * Ask the glasses for RTP over UDP instead of interleaved on the RTSP TCP connection. Over TCP
     * a slow moment builds a backlog that is replayed late; over UDP late packets are simply lost.
     * If the glasses refuse it, the next handshake uses TCP.
     */
    private val preferUdp: Boolean = false,
    /**
     * A relative track control (`a=control:track0`) without a Content-Base is appended to the stream
     * URL (`.../h264/track0`), as VLC and ffmpeg do; TuneBuds' server answers 404 to the RFC 3986
     * resolution (`/track0`). Off: resolve against the URL like a web link.
     */
    private val appendTrackControl: Boolean = false,
) {
    companion object {
        const val PORT = 8554
        const val URL = "rtsp://127.0.0.1:8554/live/"
        private const val PORT_RELEASE_WAIT_MS = 1_500L
        private const val PORT_RETRY_MS = 50L
        private const val MAX_EARLY_PACKETS = 256
    }

    private val active = AtomicBoolean(false)
    private val upstreamLock = Any()
    private val upstreamWriteLock = Any()
    private val cseq = AtomicInteger(1)
    private val sessionIds = AtomicInteger(1)
    private val clients = CopyOnWriteArrayList<Viewer>()
    @Volatile private var server: ServerSocket? = null
    @Volatile private var upstream: Socket? = null
    @Volatile private var description: RtspDescription? = null
    @Volatile private var upstreamSession: String? = null
    private var streaming = false // Guarded by upstreamLock.
    private var keepaliveMethod = "OPTIONS"
    private var keepalive: Thread? = null
    @Volatile private var lastVideoPacketAt = 0L
    /** Debug builds: interleaved packets per channel (0/1 video RTP/RTCP, 2/3 audio). */
    private val channelCounts = java.util.concurrent.ConcurrentHashMap<Int, Int>()
    /** UDP receive sockets per upstream track (RTP, RTCP); swapped atomically, closed on teardown. */
    @Volatile private var upstreamUdp: List<Pair<RtspTrack, Pair<DatagramSocket, DatagramSocket>>> = emptyList()
    @Volatile private var udpRefused = false
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val upstreamUrl: String get() = "rtsp://$upstreamHost" +
        (if (upstreamPort == 554) "" else ":$upstreamPort") + streamPath
    private val localBase: String get() = "rtsp://127.0.0.1:${server?.localPort}/live/"

    fun start(): Int {
        check(active.compareAndSet(false, true))
        val listener = ServerSocket()
        try {
            listener.reuseAddress = true
            listener.bind(InetSocketAddress(loopback, listenPort))
        } catch (error: IOException) {
            listener.close()
            active.set(false)
            throw IOException("Cannot open local RTSP port $listenPort. Stop the other live stream or app using that port, then retry.", error)
        }
        server = listener
        worker("accept") {
            while (active.get()) {
                try {
                    val socket = listener.accept().apply { tcpNoDelay = true }
                    val viewer = Viewer(socket)
                    clients.add(viewer)
                    if (!active.get() || viewer.closed.get()) {
                        viewer.close()
                        clients.remove(viewer)
                    } else worker("client") { handleClient(viewer) }
                } catch (error: IOException) {
                    if (active.get()) log("accept failed: ${error.message}")
                    break
                }
            }
        }
        return listener.localPort
    }

    /**
     * [start], waiting up to [timeoutMs] while a just-stopped relay still holds the fixed port.
     * On Android, closing a ServerSocket whose thread is blocked in accept() frees the port only
     * once that thread wakes, so starting the next probe attempt right away failed with
     * EADDRINUSE ("Cannot open local RTSP port 8554"). A port that stays taken by another stream
     * or app still fails, with the same message.
     */
    suspend fun startWhenPortFree(timeoutMs: Long = PORT_RELEASE_WAIT_MS): Int {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            try {
                return start()
            } catch (error: IOException) {
                if (error.cause !is BindException || System.currentTimeMillis() >= deadline) throw error
                delay(PORT_RETRY_MS)
            }
        }
    }

    /** No handshake lock, thread join or socket write on the caller (UI) thread. */
    fun stop() {
        active.set(false)
        runCatching { server?.close() }
        server = null
        keepalive?.interrupt()
        clients.forEach { it.close() }
        val socket = upstream
        val session = upstreamSession
        val aggregate = description?.aggregateUrl
        if (socket != null && session != null && aggregate != null) {
            // Best-effort RTSP teardown, with a separate deadline closer. Neither
            // a socket write nor its write lock can delay the Stop button.
            worker("teardown") {
                try { sendUpstream(socket, request("TEARDOWN", aggregate, listOf("Session: $session"))) }
                catch (_: IOException) { }
                finally { runCatching { socket.close() } }
            }
            worker("close-deadline") {
                Thread.sleep(250)
                runCatching { socket.close() }
            }
        } else {
            // Cancel a pending DESCRIBE/SETUP immediately.
            runCatching { socket?.close() }
        }
        upstream = null
        description = null
        upstreamSession = null
        closeUpstreamUdp()
    }

    private fun ensureUpstream(): RtspDescription = synchronized(upstreamLock) {
        description?.let { return@synchronized it }
        if (!active.get()) throw IOException("Relay stopped")
        val socket = Socket()
        upstream = socket // Publish before connect/read so Stop can cancel the handshake.
        try {
            if (!active.get()) throw IOException("Relay stopped")
            socket.connect(InetSocketAddress(upstreamHost, upstreamPort), 5_000)
            socket.soTimeout = 10_000
            socket.tcpNoDelay = true
            val options = exchange(socket, "OPTIONS", upstreamUrl)
            val describe = exchange(socket, "DESCRIBE", upstreamUrl, listOf("Accept: application/sdp"))
            // exchange already read the body. Never read it a second time.
            val full = RtspDescription.from(describe, upstreamUrl, appendTrackControl)
            val parsed = if (videoOnly) full.videoOnly() else full
            log("SDP received ${describe.body.size} bytes, ${full.tracks.size} tracks" +
                if (parsed.tracks.size != full.tracks.size) "; setting up video only" else "")
            if (com.fersaiyan.cyanbridge.BuildConfig.DEBUG) {
                log("DESCRIBE headers: ${describe.lines.drop(1).joinToString(" | ")}")
                log("SDP: ${String(describe.body, Charsets.US_ASCII).replace("\r", "").replace("\n", " | ")}")
                parsed.tracks.forEach { log("track ${it.mediaType} SETUP url=${it.controlUrl}") }
            }
            var session: String? = null
            val useUdp = preferUdp && !udpRefused
            val udpSockets = mutableListOf<Pair<RtspTrack, Pair<DatagramSocket, DatagramSocket>>>()
            try {
                parsed.tracks.forEach { track ->
                    val sockets = if (useUdp) upstreamUdpPair().also { udpSockets += track to it } else null
                    val requested = if (sockets != null) {
                        "RTP/AVP;unicast;client_port=${sockets.first.localPort}-${sockets.second.localPort}"
                    } else {
                        "RTP/AVP/TCP;unicast;interleaved=${track.rtpChannel}-${track.rtcpChannel}"
                    }
                    val headers = mutableListOf("Transport: $requested")
                    session?.let { headers.add("Session: $it") }
                    val response = try {
                        exchange(socket, "SETUP", track.controlUrl, headers)
                    } catch (error: IOException) {
                        if (sockets != null) {
                            udpRefused = true
                            log("glasses refused UDP transport (${error.message}); the next attempt uses TCP")
                        }
                        throw error
                    }
                    session = response.header("Session")?.substringBefore(';') ?: session
                    val transport = response.header("Transport").orEmpty()
                    val accepted = if (sockets != null) {
                        !transport.contains("TCP", ignoreCase = true) && transport.contains("client_port", ignoreCase = true)
                    } else {
                        transport.contains("interleaved=${track.rtpChannel}-${track.rtcpChannel}")
                    }
                    if (!accepted) {
                        if (sockets != null) {
                            udpRefused = true
                            log("glasses answered UDP SETUP with '$transport'; the next attempt uses TCP")
                        }
                        throw IOException("Unexpected glasses transport: $transport")
                    }
                    log(if (sockets != null) "glasses ${track.mediaType} over UDP: $transport" else "glasses ${track.mediaType} transport: $transport")
                }
            } catch (error: Exception) {
                udpSockets.forEach { (_, pair) -> pair.first.close(); pair.second.close() }
                throw error
            }
            closeUpstreamUdp()
            upstreamUdp = udpSockets
            val sessionId = session ?: throw IOException("Missing glasses RTSP Session")
            if (!active.get()) throw IOException("Relay stopped")
            upstreamSession = sessionId
            description = parsed
            streaming = false
            keepaliveMethod = if (options.header("Public").orEmpty().contains("GET_PARAMETER", ignoreCase = true)) "GET_PARAMETER" else "OPTIONS"
            // Start PLAY only once a local player is subscribed. Otherwise the
            // first H264 keyframe may be discarded during local DESCRIBE/SETUP.
            log("glasses session prepared: $sessionId")
            parsed
        } catch (error: Exception) {
            runCatching { socket.close() }
            if (upstream === socket) upstream = null
            closeUpstreamUdp()
            log("glasses handshake failed: ${error.message}")
            throw error
        }
    }

    private fun play(viewer: Viewer, message: RtspMessage) = synchronized(upstreamLock) {
        val parsed = ensureUpstream()
        val socket = upstream ?: throw IOException("Glasses disconnected")
        val session = upstreamSession ?: throw IOException("Missing glasses Session")
        // Media the glasses send before their PLAY reply (EyeVue sends RTCP first).
        val early = mutableListOf<Pair<Int, ByteArray>>()
        if (!streaming) {
            try {
                exchange(socket, "PLAY", parsed.aggregateUrl,
                    listOf("Session: $session") + listOfNotNull(upstreamPlayRange?.let { "Range: $it" })) { channel, payload ->
                    if (early.size < MAX_EARLY_PACKETS) early += channel to payload
                }
            } catch (error: Exception) {
                // The glasses may already be streaming on this socket. Re-sending PLAY on it
                // only reads media as a reply, so the next viewer must start a fresh handshake.
                log("glasses PLAY failed (${error.message}); resetting the glasses session")
                resetUpstream(socket)
                throw error
            }
        }
        // Serialize the complete PLAY response before any RTP, including the
        // very first keyframe already buffered in the upstream socket.
        viewer.reply(message, headers = listOf("Session: ${viewer.session}", "Range: npt=0.000-"))
        viewer.playing = true
        if (!streaming) {
            streaming = true
            lastVideoPacketAt = System.nanoTime()
            val input = socket.getInputStream()
            val videoChannel = parsed.tracks.firstOrNull { it.mediaType == "video" }?.rtpChannel
            val udp = upstreamUdp
            val arrival = RtpArrivalStats(if (udp.isEmpty()) "TCP" else "UDP", log, clockMs = { System.nanoTime() / 1_000_000L })
            if (early.isNotEmpty()) {
                early.forEach { (channel, payload) -> onUpstreamMedia(channel, payload, videoChannel, arrival) }
                log("forwarded ${early.size} packet(s) the glasses sent before the PLAY reply")
            }
            if (udp.isNotEmpty()) {
                // The TCP connection now only carries RTSP keepalive replies; stalls are caught by
                // the video watchdog below, not by a read timeout.
                runCatching { socket.soTimeout = 0 }
                udp.forEach { (track, pair) ->
                    worker("udp-rtp") { receiveUpstreamUdp(pair.first, track.rtpChannel, socket, videoChannel, arrival) }
                    worker("udp-rtcp") { receiveUpstreamUdp(pair.second, track.rtcpChannel, socket, videoChannel, arrival) }
                }
            }
            worker("upstream") { pumpUpstream(socket, input, videoChannel, arrival) }
            val ping = keepaliveMethod
            keepalive = worker("keepalive") {
                try {
                    while (active.get() && upstream === socket && !socket.isClosed) {
                        Thread.sleep(5_000)
                        if (upstream === socket && !socket.isClosed) {
                            if (videoChannel != null && System.nanoTime() - lastVideoPacketAt > 15_000_000_000L) {
                                log("no video RTP for 15 seconds; closing stalled session")
                                socket.close()
                                break
                            }
                            sendUpstream(socket, request(ping, parsed.aggregateUrl, listOf("Session: $session")))
                        }
                    }
                } catch (_: InterruptedException) {
                } catch (error: IOException) {
                    log("keepalive failed: ${error.message}")
                    runCatching { socket.close() }
                }
            }
            log("glasses session playing: $session")
        }
    }

    private fun request(method: String, url: String, headers: List<String> = emptyList()) =
        RtspMessage(listOf("$method $url RTSP/1.0", "CSeq: ${cseq.getAndIncrement()}",
            "User-Agent: CyanBridge LibVLC relay") + headers)

    private fun sendUpstream(socket: Socket, message: RtspMessage) = synchronized(upstreamWriteLock) {
        socket.getOutputStream().apply { write(message.bytes()); flush() }
    }

    private fun exchange(
        socket: Socket,
        method: String,
        url: String,
        headers: List<String> = emptyList(),
        interleaved: ((channel: Int, payload: ByteArray) -> Unit)? = null,
    ): RtspMessage {
        sendUpstream(socket, request(method, url, headers))
        val input = socket.getInputStream()
        var skipped = 0
        while (true) {
            val response = readRtspMessageSkippingInterleaved(input) { channel, payload ->
                skipped++
                interleaved?.invoke(channel, payload)
            } ?: throw IOException("Glasses disconnected")
            if (!response.firstLine.startsWith("RTSP/")) {
                // A request from the glasses (keepalive, ANNOUNCE) is not our reply.
                sendUpstream(socket, RtspMessage(listOf("RTSP/1.0 200 OK", "CSeq: ${response.header("CSeq") ?: "0"}")))
                continue
            }
            log("glasses $method: ${response.firstLine}" + if (skipped > 0) " (after $skipped interleaved packet(s))" else "")
            return response.requireOk()
        }
    }

    /** Drops a glasses session whose control channel is no longer usable. Caller holds [upstreamLock]. */
    private fun resetUpstream(socket: Socket) {
        val session = upstreamSession
        val aggregate = description?.aggregateUrl
        if (session != null && aggregate != null) {
            runCatching { sendUpstream(socket, request("TEARDOWN", aggregate, listOf("Session: $session"))) }
        }
        runCatching { socket.close() }
        if (upstream === socket) {
            upstream = null
            description = null
            upstreamSession = null
            streaming = false
            closeUpstreamUdp()
        }
    }

    private fun closeUpstreamUdp() {
        val sockets = upstreamUdp
        upstreamUdp = emptyList()
        sockets.forEach { (_, pair) -> pair.first.close(); pair.second.close() }
    }

    /** One media packet from the glasses (TCP interleaved or UDP), fanned out to every viewer. */
    private fun onUpstreamMedia(channel: Int, payload: ByteArray, videoChannel: Int?, arrival: RtpArrivalStats?) {
        if (channel == videoChannel) {
            lastVideoPacketAt = System.nanoTime()
            arrival?.onPacket(payload)
        }
        clients.forEach { it.media(channel, payload) }
    }

    private fun receiveUpstreamUdp(
        datagrams: DatagramSocket,
        channel: Int,
        control: Socket,
        videoChannel: Int?,
        arrival: RtpArrivalStats,
    ) {
        val buffer = ByteArray(65_535)
        val packet = DatagramPacket(buffer, buffer.size)
        var first = true
        try {
            while (active.get() && upstream === control && !datagrams.isClosed) {
                packet.length = buffer.size
                datagrams.receive(packet)
                if (first) {
                    log("first upstream UDP packet channel=$channel bytes=${packet.length} from ${packet.address?.hostAddress}")
                    first = false
                }
                onUpstreamMedia(channel, buffer.copyOf(packet.length), videoChannel, arrival)
            }
        } catch (_: IOException) {
            // Closed with the session.
        }
    }

    /** An even/odd UDP port pair on every interface (the glasses send to the phone's Wi-Fi Direct address). */
    private fun upstreamUdpPair(): Pair<DatagramSocket, DatagramSocket> {
        repeat(64) {
            val rtp = DatagramSocket(InetSocketAddress(0))
            if (rtp.localPort % 2 != 0 || rtp.localPort == 65535) { rtp.close(); return@repeat }
            try {
                val rtcp = DatagramSocket(InetSocketAddress(rtp.localPort + 1))
                runCatching { rtp.receiveBufferSize = 1 shl 20 }
                return rtp to rtcp
            } catch (_: IOException) { rtp.close() }
        }
        throw IOException("Unable to allocate UDP ports for the glasses stream")
    }

    private fun pumpUpstream(socket: Socket, input: java.io.InputStream, videoChannel: Int?, arrival: RtpArrivalStats?) {
        val seen = mutableSetOf<Int>()
        try {
            while (active.get() && upstream === socket) {
                val first = input.read()
                if (first < 0) break
                if (first == '$'.code) {
                    val header = readRtspBytes(input, 3)
                    val channel = header[0].toInt() and 255
                    val size = ((header[1].toInt() and 255) shl 8) or (header[2].toInt() and 255)
                    val payload = readRtspBytes(input, size)
                    onUpstreamMedia(channel, payload, videoChannel, arrival)
                    if (seen.add(channel)) log("first upstream packet channel=$channel bytes=$size")
                    if (com.fersaiyan.cyanbridge.BuildConfig.DEBUG) {
                        val n = channelCounts.merge(channel, 1, Int::plus) ?: 1
                        if (n == 50 || n % 1000 == 0) log("upstream channel=$channel packets=$n (last $size bytes)")
                    }
                } else {
                    val message = readRtspMessage(input, first) ?: break
                    if (!message.firstLine.startsWith("RTSP/")) {
                        sendUpstream(socket, RtspMessage(listOf("RTSP/1.0 200 OK",
                            "CSeq: ${message.header("CSeq") ?: "0"}")))
                    }
                }
            }
        } catch (error: IOException) {
            if (active.get()) log("glasses stream closed: ${error.message}")
        } finally {
            runCatching { socket.close() }
            synchronized(upstreamLock) {
                if (upstream === socket) {
                    description = null
                    upstreamSession = null
                    streaming = false
                    upstream = null
                    closeUpstreamUdp()
                    keepalive?.interrupt()
                    clients.forEach { it.close() }
                }
            }
        }
    }

    private inner class Viewer(val socket: Socket) {
        val session = "CB${sessionIds.getAndIncrement()}"
        val queue = ArrayBlockingQueue<ByteArray>(128)
        val closed = AtomicBoolean(false)
        val subscriptions = CopyOnWriteArrayList<Subscription>()
        @Volatile var playing = false
        private val writer = Thread({
            try {
                val output = socket.getOutputStream()
                while (!closed.get()) {
                    output.write(queue.take())
                    output.flush()
                }
            } catch (_: InterruptedException) {
            } catch (_: IOException) {
            } finally { close() }
        }, "glasses-rtsp-writer").apply { isDaemon = true }

        init { writer.start() }

        fun send(bytes: ByteArray) {
            if (!closed.get() && !queue.offer(bytes)) {
                log("disconnecting slow viewer $session")
                close() // Never block the upstream reader or another client's picture/audio.
            }
        }

        fun reply(request: RtspMessage, status: String = "200 OK", headers: List<String> = emptyList(), body: ByteArray = byteArrayOf()) {
            send(RtspMessage(listOf("RTSP/1.0 $status", "CSeq: ${request.header("CSeq") ?: "0"}") +
                headers + "Content-Length: ${body.size}", body).bytes())
        }

        fun media(channel: Int, payload: ByteArray) {
            if (!playing || closed.get()) return
            subscriptions.forEach { subscription ->
                when (channel) {
                    subscription.track.rtpChannel -> subscription.send(this, false, payload)
                    subscription.track.rtcpChannel -> subscription.send(this, true, payload)
                }
            }
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            playing = false
            runCatching { socket.close() }
            subscriptions.forEach { it.close() }
            subscriptions.clear()
            queue.clear()
            writer.interrupt()
            clients.remove(this)
        }
    }

    private class Subscription(
        val track: RtspTrack,
        val channels: Pair<Int, Int>? = null,
        val udp: Pair<DatagramSocket, DatagramSocket>? = null,
    ) {
        fun send(viewer: Viewer, rtcp: Boolean, payload: ByteArray) {
            if (channels != null) {
                val channel = if (rtcp) channels.second else channels.first
                viewer.send(byteArrayOf('$'.code.toByte(), channel.toByte(), (payload.size shr 8).toByte(), payload.size.toByte()) + payload)
            } else if (udp != null) {
                try {
                    (if (rtcp) udp.second else udp.first).send(DatagramPacket(payload, payload.size))
                } catch (_: IOException) { viewer.close() }
            }
        }
        fun close() { udp?.let { it.first.close(); it.second.close() } }
    }

    private fun handleClient(viewer: Viewer) {
        try {
            val input = viewer.socket.getInputStream()
            while (active.get() && !viewer.closed.get()) {
                val first = input.read()
                if (first < 0) break
                if (first == '$'.code) {
                    // Drain local RTCP reports/BYE. A viewer must not end the shared session.
                    val header = readRtspBytes(input, 3)
                    readRtspBytes(input, ((header[1].toInt() and 255) shl 8) or (header[2].toInt() and 255))
                    continue
                }
                val request = readRtspMessage(input, first) ?: break
                val method = request.firstLine.substringBefore(' ')
                log("viewer ${viewer.session}: ${request.firstLine}")
                when (method) {
                    "OPTIONS" -> viewer.reply(request, headers = listOf("Public: OPTIONS, DESCRIBE, SETUP, PLAY, PAUSE, TEARDOWN, GET_PARAMETER"))
                    "GET_PARAMETER" -> viewer.reply(request, headers = listOf("Session: ${viewer.session}"))
                    "DESCRIBE" -> {
                        val parsed = ensureUpstream()
                        viewer.reply(request, headers = listOf("Content-Base: $localBase", "Content-Type: application/sdp"), body = parsed.localSdp)
                    }
                    "SETUP" -> setup(viewer, request)
                    "PLAY" -> {
                        if (viewer.subscriptions.isEmpty()) viewer.reply(request, "455 Method Not Valid in This State")
                        else play(viewer, request)
                    }
                    "PAUSE", "TEARDOWN" -> {
                        viewer.playing = false
                        if (method == "TEARDOWN") {
                            viewer.subscriptions.forEach { it.close() }
                            viewer.subscriptions.clear()
                        }
                        viewer.reply(request, headers = listOf("Session: ${viewer.session}"))
                    }
                    else -> viewer.reply(request, "501 Not Implemented")
                }
            }
        } catch (error: Exception) {
            if (active.get() && !viewer.closed.get()) log("viewer ${viewer.session} closed: ${error.message}")
        } finally { viewer.close() }
    }

    private fun setup(viewer: Viewer, request: RtspMessage) {
        val url = request.firstLine.split(' ').getOrNull(1).orEmpty()
        val index = url.substringAfterLast('/').removePrefix("track").toIntOrNull()?.minus(1)
        val track = index?.let { ensureUpstream().tracks.getOrNull(it) }
        if (track == null) { viewer.reply(request, "404 Not Found"); return }
        val transport = request.header("Transport").orEmpty()
        if (viewer.playing) { viewer.reply(request, "455 Method Not Valid in This State"); return }
        val subscription: Subscription
        val replyTransport: String
        if (transport.contains("RTP/AVP/TCP", ignoreCase = true)) {
            val match = Regex("interleaved=(\\d+)-(\\d+)", RegexOption.IGNORE_CASE).find(transport)
            val rtp = match?.groupValues?.get(1)?.toIntOrNull()
            val rtcp = match?.groupValues?.get(2)?.toIntOrNull()
            if (rtp == null || rtcp == null || rtp !in 0..255 || rtcp !in 0..255 || rtp == rtcp) {
                viewer.reply(request, "461 Unsupported Transport"); return
            }
            subscription = Subscription(track, rtp to rtcp)
            replyTransport = "RTP/AVP/TCP;unicast;interleaved=$rtp-$rtcp"
        } else {
            val match = Regex("client_port=(\\d+)-(\\d+)", RegexOption.IGNORE_CASE).find(transport)
            val rtp = match?.groupValues?.get(1)?.toIntOrNull()
            val rtcp = match?.groupValues?.get(2)?.toIntOrNull()
            if (rtp == null || rtcp == null || rtp !in 1..65535 || rtcp !in 1..65535) {
                viewer.reply(request, "461 Unsupported Transport"); return
            }
            val sockets = udpPair()
            sockets.first.connect(loopback, rtp)
            sockets.second.connect(loopback, rtcp)
            subscription = Subscription(track, udp = sockets)
            replyTransport = "RTP/AVP;unicast;client_port=$rtp-$rtcp;server_port=${sockets.first.localPort}-${sockets.second.localPort};source=127.0.0.1"
            // Drain client RTCP on the actual advertised RTCP port, without forwarding BYE.
            worker("udp-rtcp") {
                try {
                    val packet = DatagramPacket(ByteArray(65535), 65535)
                    while (!sockets.second.isClosed) { packet.length = packet.data.size; sockets.second.receive(packet) }
                } catch (_: IOException) { }
            }
        }
        viewer.subscriptions.filter { it.track == track }.forEach { it.close(); viewer.subscriptions.remove(it) }
        viewer.subscriptions.add(subscription)
        viewer.reply(request, headers = listOf("Transport: $replyTransport", "Session: ${viewer.session};timeout=60"))
    }

    private fun udpPair(): Pair<DatagramSocket, DatagramSocket> {
        repeat(64) {
            val rtp = DatagramSocket(InetSocketAddress(loopback, 0))
            if (rtp.localPort % 2 != 0 || rtp.localPort == 65535) { rtp.close(); return@repeat }
            try { return rtp to DatagramSocket(InetSocketAddress(loopback, rtp.localPort + 1)) }
            catch (_: IOException) { rtp.close() }
        }
        throw IOException("Unable to allocate local RTP/RTCP ports")
    }

    private fun worker(name: String, block: () -> Unit): Thread =
        Thread(block, "glasses-rtsp-$name").apply { isDaemon = true; start() }
}
