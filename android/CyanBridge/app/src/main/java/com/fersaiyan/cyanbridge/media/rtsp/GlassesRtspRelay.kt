package com.fersaiyan.cyanbridge.media.rtsp

import com.fersaiyan.cyanbridge.shared.media.rtsp.LiveVideoControl
import com.fersaiyan.cyanbridge.shared.media.rtsp.LiveVideoProfile
import com.fersaiyan.cyanbridge.shared.media.rtsp.RtpArrivalStats
import com.fersaiyan.cyanbridge.shared.media.rtsp.RtspDescription
import com.fersaiyan.cyanbridge.shared.media.rtsp.RtspMessage
import com.fersaiyan.cyanbridge.shared.media.rtsp.RtspTrack
import kotlinx.coroutines.delay
import java.io.BufferedInputStream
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
    /** Asks the glasses for a video quality before the stream opens; null never asks. */
    private val videoControl: GlassesVideoControl? = null,
) {
    companion object {
        const val PORT = 8554
        const val URL = "rtsp://127.0.0.1:8554/live/"
        private const val PORT_RELEASE_WAIT_MS = 1_500L
        private const val PORT_RETRY_MS = 50L
        private const val MAX_EARLY_PACKETS = 256
        private const val VIDEO_CONTROL_TIMEOUT_MS = 3_000
        /** Glasses without the control may not answer the question at all. */
        private const val VIDEO_CONTROL_ANSWER_MS = 1_500
        /** The question and the setting together never hold a stream up longer. */
        const val VIDEO_CONTROL_LIMIT_MS = 4_000L
        private const val BENCH_RECEIVE_BUFFER = 16 * 1024
        private const val ENCODER_START_RETRIES = 8
        private const val ENCODER_START_RETRY_MS = 250L
        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val READ_TIMEOUT_MS = 10_000
        private const val TEARDOWN_REPLY_MS = 1_000L
        /** How long the glasses may take to answer [stop]'s TEARDOWN; a blocked socket never holds Stop up longer. */
        private const val STOP_REPLY_MS = 250L
        private const val REOPEN_TIMEOUT_MS = 3_000
        private const val KEPT_CONNECTION_REPLY_MS = 1_000
        private const val FILLER_INTERVAL_MS = 1_000L
        private const val FLUSH_FILLERS = 5
        private const val FLUSH_INTERVAL_MS = 100L
    }

    private val active = AtomicBoolean(false)
    val isRunning: Boolean get() = active.get()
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
    /** Reads [upstream]; one buffer for its whole life, so nothing is lost between its readers. */
    @Volatile private var upstreamInput: BufferedInputStream? = null
    /** Quiet video ([closeVideo]): no glasses session, viewers held. */
    @Volatile var videoClosed = false
        private set
    private val videoHold = RtpVideoHold { System.nanoTime() / 1_000_000L } // Guarded by itself.
    @Volatile private var teardownCSeq: String? = null
    @Volatile private var teardownDone = CountDownLatch(0)
    @Volatile private var dataAfterReopen: CountDownLatch? = null
    @Volatile private var onPictureStart: (() -> Unit)? = null
    private var filler: Thread? = null

    /**
     * Open from a SET_PARAMETER until its reply: the glasses set up their encoder anew. Nothing may end their session or
     * their live mode in between, or their camera can stay on. Guarded by [changeLock] together with the end of [active].
     */
    private var videoChange: CountDownLatch? = null
    private val changeLock = Any()

    /**
     * [stop]'s TEARDOWN. Its connection is read on until the glasses answer or close it: whatever ends their live mode
     * next cannot overtake it, and closing a connection with unread video could throw it away.
     */
    private class Goodbye(val socket: Socket, val teardown: RtspMessage) {
        val answered = CountDownLatch(1)
        val done = CountDownLatch(1)
    }
    @Volatile private var goodbye: Goodbye? = null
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
        val socket = upstream
        val session = upstreamSession
        val aggregate = description?.aggregateUrl
        // Set before the reader of the connection sees the end of [active].
        val leaving = if (socket == null || session == null || aggregate == null) null
        else Goodbye(socket, request("TEARDOWN", aggregate, listOf("Session: $session"))).also { goodbye = it }
        val changing = synchronized(changeLock) {
            active.set(false)
            videoChange?.takeIf { it.count > 0 }
        }
        runCatching { server?.close() }
        server = null
        keepalive?.interrupt()
        clients.forEach { it.close() }
        if (leaving != null) {
            // Best-effort RTSP teardown, with a separate deadline closer. Neither
            // a socket write nor its write lock can delay the Stop button.
            worker("teardown") {
                try {
                    sendUpstream(leaving.socket, leaving.teardown)
                    leaving.answered.await(STOP_REPLY_MS, TimeUnit.MILLISECONDS)
                } catch (_: IOException) {
                } finally {
                    runCatching { leaving.socket.close() }
                    leaving.done.countDown()
                }
            }
            worker("close-deadline") {
                Thread.sleep(STOP_REPLY_MS)
                runCatching { leaving.socket.close() }
            }
        } else if (changing == null) {
            // Cancel a pending DESCRIBE/SETUP immediately. A video change closes its connection itself, after the reply.
            runCatching { socket?.close() }
        }
        upstream = null
        description = null
        upstreamSession = null
        closeUpstreamUdp()
    }

    /** After [stop]: blocks until the glasses answered the last video change and the TEARDOWN, or took too long. */
    fun awaitStopped() {
        synchronized(changeLock) { videoChange }?.await(VIDEO_CONTROL_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
        goodbye?.done?.await(TEARDOWN_REPLY_MS, TimeUnit.MILLISECONDS)
    }

    private fun ensureUpstream(): RtspDescription = synchronized(upstreamLock) {
        description?.let { return@synchronized it }
        videoControl?.takeIf { it.asks }?.let(::negotiateVideo)
        openUpstream()
    }

    /** Prepares a glasses session on a new connection, or on [kept]. Caller holds [upstreamLock]. */
    private fun openUpstream(kept: Socket? = null, connectTimeoutMs: Int = CONNECT_TIMEOUT_MS, readTimeoutMs: Int = READ_TIMEOUT_MS): RtspDescription {
        val socket = kept ?: Socket()
        try {
            if (kept == null) connectUpstream(socket, connectTimeoutMs)
            socket.soTimeout = readTimeoutMs
            val options = if (kept == null) exchange(socket, "OPTIONS", upstreamUrl) else null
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
            if (options != null) {
                keepaliveMethod = if (options.header("Public").orEmpty().contains("GET_PARAMETER", ignoreCase = true)) "GET_PARAMETER" else "OPTIONS"
            }
            // Start PLAY only once a local player is subscribed. Otherwise the
            // first H264 keyframe may be discarded during local DESCRIBE/SETUP.
            log("glasses session prepared: $sessionId")
            return parsed
        } catch (error: Exception) {
            runCatching { socket.close() }
            if (upstream === socket) upstream = null
            closeUpstreamUdp()
            log("glasses handshake failed: ${error.message}")
            throw error
        }
    }

    /** Publishes [socket] before connecting, so Stop can cancel the handshake. */
    private fun connectUpstream(socket: Socket, timeoutMs: Int = CONNECT_TIMEOUT_MS) {
        if (!active.get()) throw IOException("Relay stopped")
        upstream = socket
        if (!active.get()) throw IOException("Relay stopped")
        if (RtspDebugFlags.bench) socket.receiveBufferSize = BENCH_RECEIVE_BUFFER
        socket.connect(InetSocketAddress(upstreamHost, upstreamPort), timeoutMs)
        socket.soTimeout = READ_TIMEOUT_MS
        socket.tcpNoDelay = true
        upstreamInput = socket.getInputStream().buffered(1 shl 16)
    }

    /**
     * Asks for the wanted quality on a connection of its own, before DESCRIBE, so the stream description already has
     * the new size. Best effort: glasses that don't know the request, refuse it or stop answering still stream.
     */
    private fun negotiateVideo(control: GlassesVideoControl) {
        val socket = Socket()
        var answered = false
        var timeUp = false // Guarded by changeLock.
        val limit = worker("video-control-limit") {
            try {
                Thread.sleep(VIDEO_CONTROL_LIMIT_MS)
                val changing = synchronized(changeLock) { timeUp = true; videoChange }
                changing?.await(VIDEO_CONTROL_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
                runCatching { socket.close() }
            } catch (_: InterruptedException) { }
        }
        try {
            connectUpstream(socket, VIDEO_CONTROL_ANSWER_MS)
            socket.soTimeout = VIDEO_CONTROL_ANSWER_MS
            fun ask(method: String, body: ByteArray = byteArrayOf()) = exchangeAny(socket, method, "*",
                listOf("Content-Type: ${LiveVideoControl.CONTENT_TYPE}", "Content-Length: ${body.size}"), body)

            fun change(wanted: LiveVideoProfile): RtspMessage {
                val replied = CountDownLatch(1)
                synchronized(changeLock) {
                    if (!active.get()) throw IOException("Relay stopped")
                    if (timeUp) throw IOException("no time left to change the video")
                    videoChange = replied
                }
                return try { ask("SET_PARAMETER", LiveVideoControl.requestBody(wanted)) } finally { replied.countDown() }
            }

            val current = LiveVideoControl.parseProfile(ask("GET_PARAMETER").body)
            answered = true
            socket.soTimeout = VIDEO_CONTROL_TIMEOUT_MS
            if (current == null) {
                log("glasses have no live video control")
                control.onUnsupported()
                return
            }
            val wanted = control.wanted(current)
            if (wanted == null) {
                control.onStreaming(current, refused = false)
                return
            }
            var reply = change(wanted)
            var retries = 0
            // 503: live mode is on but the camera encoder has not started yet.
            while (reply.firstLine.contains(" 503 ") && retries++ < ENCODER_START_RETRIES && active.get()) {
                Thread.sleep(ENCODER_START_RETRY_MS)
                reply = change(wanted)
            }
            if (!active.get()) throw IOException("Relay stopped")
            val now = LiveVideoControl.parseProfile(ask("GET_PARAMETER").body) ?: current
            log("live video ${wanted.encode()} -> ${reply.firstLine}; glasses stream ${now.encode()}")
            control.onStreaming(now, refused = !wanted.sameStreamAs(now))
        } catch (error: Exception) {
            if (!active.get()) throw error
            log("live video control failed (${error.message}); opening the stream as it is")
            if (!answered) control.onNoAnswer()
        } finally {
            limit.interrupt()
            runCatching { socket.close() }
            if (upstream === socket) upstream = null
        }
    }

    private fun play(viewer: Viewer, message: RtspMessage) = synchronized(upstreamLock) {
        val parsed = ensureUpstream()
        if (videoClosed) {
            // Joins during quiet video: the picture comes when the glasses stream again.
            viewer.replyPlaying(message)
            return@synchronized
        }
        val socket = upstream ?: throw IOException("Glasses disconnected")
        val session = upstreamSession ?: throw IOException("Missing glasses Session")
        var early = emptyList<Pair<Int, ByteArray>>()
        if (!streaming) {
            try {
                early = playUpstream(socket, parsed, session)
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
        viewer.replyPlaying(message)
        if (!streaming) startStreaming(socket, parsed, session, early)
    }

    /** Sends PLAY; returns the media the glasses sent before their reply (EyeVue sends RTCP first). */
    private fun playUpstream(socket: Socket, parsed: RtspDescription, session: String): List<Pair<Int, ByteArray>> {
        val early = mutableListOf<Pair<Int, ByteArray>>()
        exchange(socket, "PLAY", parsed.aggregateUrl,
            listOf("Session: $session") + listOfNotNull(upstreamPlayRange?.let { "Range: $it" })) { channel, payload ->
            if (early.size < MAX_EARLY_PACKETS) early += channel to payload
        }
        return early
    }

    /** Relays a session that plays. Caller holds [upstreamLock]. */
    private fun startStreaming(socket: Socket, parsed: RtspDescription, session: String, early: List<Pair<Int, ByteArray>>) {
        streaming = true
        lastVideoPacketAt = System.nanoTime()
        val input = upstreamInput ?: throw IOException("Glasses disconnected")
        val videoChannel = parsed.tracks.firstOrNull { it.mediaType == "video" }?.rtpChannel
        val udp = upstreamUdp
        val arrival = RtpArrivalStats(if (udp.isEmpty()) "TCP" else "UDP", log,
            clockMs = { System.nanoTime() / 1_000_000L },
            onBitrate = { kbps -> videoControl?.onMeasured(kbps) },
            windowMs = if (RtspDebugFlags.bench) 1_000L else 5_000L)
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
                        synchronized(upstreamWriteLock) {
                            // Nothing after the TEARDOWN of quiet video: its reply would be read as the next request's.
                            if (!videoClosed) sendUpstream(socket, request(ping, parsed.aggregateUrl, listOf("Session: $session")))
                        }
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

    /**
     * Quiet video: ends the glasses' RTSP session so they stop sending, and keeps the viewers. They stay connected to
     * this relay and get fillers ([RtpVideoHold]), because a LibVLC that is stopped and started again needs much
     * longer to its first picture. Blocks for the glasses' answer. False when no video-only H.264 stream runs.
     */
    fun closeVideo(): Boolean {
        val socket = synchronized(upstreamLock) {
            val current = upstream ?: return false
            val session = upstreamSession ?: return false
            val parsed = description ?: return false
            if (!active.get() || !streaming || !videoOnly || !parsed.isH264()) return false
            val teardown = request("TEARDOWN", parsed.aggregateUrl, listOf("Session: $session"))
            teardownCSeq = teardown.header("CSeq")
            teardownDone = CountDownLatch(1)
            videoClosed = true
            streaming = false
            upstreamSession = null
            synchronized(videoHold) { videoHold.hold(); onPictureStart = null }
            keepalive?.interrupt()
            closeUpstreamUdp()
            try { sendUpstream(current, teardown) } catch (_: IOException) { runCatching { current.close() } }
            current
        }
        filler?.interrupt()
        filler = worker("filler") {
            try {
                // Each of the first ones pushes a picture out that the player still holds back.
                var sent = 0
                while (active.get() && sendFiller()) Thread.sleep(if (++sent < FLUSH_FILLERS) FLUSH_INTERVAL_MS else FILLER_INTERVAL_MS)
            } catch (_: InterruptedException) { }
        }
        if (!teardownDone.await(TEARDOWN_REPLY_MS, TimeUnit.MILLISECONDS)) {
            log("no TEARDOWN reply; closing the connection to the glasses")
            runCatching { socket.close() }
        }
        return true
    }

    /**
     * Ends quiet video: a new glasses session on the kept connection, or on a new one when that fails. Blocks until
     * the glasses send video data; throws when none comes within [timeoutMs]. Then only [resetVideo] helps. On a slow
     * link the first whole picture can take seconds longer: [onPictureStart] runs when the viewers get it.
     */
    fun reopenVideo(timeoutMs: Int = REOPEN_TIMEOUT_MS, onPictureStart: () -> Unit = {}) {
        if (!videoClosed) return
        val data = CountDownLatch(1)
        this.onPictureStart = onPictureStart
        val expired = AtomicBoolean(false)
        val deadline = worker("reopen-deadline") {
            try {
                Thread.sleep(timeoutMs.toLong())
                expired.set(true)
                log("glasses did not stream again within $timeoutMs ms")
                runCatching { upstream?.close() }
                data.countDown()
            } catch (_: InterruptedException) { }
        }
        try {
            synchronized(upstreamLock) {
                val kept = upstream?.takeUnless { it.isClosed }
                try {
                    resumeStreaming(kept, data, minOf(timeoutMs, if (kept != null) KEPT_CONNECTION_REPLY_MS else timeoutMs))
                } catch (error: IOException) {
                    if (kept == null || !active.get() || expired.get()) throw error
                    log("the kept connection did not reopen (${error.message}); trying a new one")
                    resumeStreaming(null, data, timeoutMs)
                }
            }
            data.await()
            if (expired.get()) throw IOException("No video data from the glasses after reopening")
        } finally { deadline.interrupt() }
    }

    /** Drops the glasses' session and every viewer; the next viewer opens the stream anew. */
    fun resetVideo() = synchronized(upstreamLock) {
        runCatching { upstream?.close() }
        upstream = null
        description = null
        upstreamSession = null
        streaming = false
        closeUpstreamUdp()
        keepalive?.interrupt()
        clients.forEach { it.close() }
        synchronized(videoHold) { videoHold.reset() }
        videoClosed = false
    }

    private fun resumeStreaming(kept: Socket?, data: CountDownLatch, timeoutMs: Int) {
        val parsed = openUpstream(kept, connectTimeoutMs = timeoutMs, readTimeoutMs = timeoutMs)
        val socket = upstream ?: throw IOException("Glasses disconnected")
        val session = upstreamSession ?: throw IOException("Missing glasses Session")
        val early = try {
            playUpstream(socket, parsed, session)
        } catch (error: IOException) {
            runCatching { socket.close() }
            if (upstream === socket) upstream = null
            upstreamSession = null
            closeUpstreamUdp()
            throw error
        }
        socket.soTimeout = READ_TIMEOUT_MS
        dataAfterReopen = data
        synchronized(videoHold) { videoHold.expectKeyFrame() }
        videoClosed = false
        startStreaming(socket, parsed, session, early)
    }

    private fun sendFiller(): Boolean = synchronized(videoHold) {
        val packet = videoHold.filler() ?: return false
        val channel = description?.tracks?.firstOrNull { it.mediaType == "video" }?.rtpChannel ?: return false
        clients.forEach { it.media(channel, packet) }
        true
    }

    private fun RtspDescription.isH264(): Boolean = String(localSdp, Charsets.US_ASCII).contains("H264/", ignoreCase = true)

    private fun request(method: String, url: String, headers: List<String> = emptyList(), body: ByteArray = byteArrayOf()) =
        RtspMessage(listOf("$method $url RTSP/1.0", "CSeq: ${cseq.getAndIncrement()}",
            "User-Agent: CyanBridge LibVLC relay") + headers, body)

    private fun sendUpstream(socket: Socket, message: RtspMessage) = synchronized(upstreamWriteLock) {
        socket.getOutputStream().apply { write(message.bytes()); flush() }
    }

    private fun exchange(
        socket: Socket,
        method: String,
        url: String,
        headers: List<String> = emptyList(),
        interleaved: ((channel: Int, payload: ByteArray) -> Unit)? = null,
    ): RtspMessage = exchangeAny(socket, method, url, headers, interleaved = interleaved).requireOk()

    /** [exchange] that returns error replies too. */
    private fun exchangeAny(
        socket: Socket,
        method: String,
        url: String,
        headers: List<String> = emptyList(),
        body: ByteArray = byteArrayOf(),
        interleaved: ((channel: Int, payload: ByteArray) -> Unit)? = null,
    ): RtspMessage {
        sendUpstream(socket, request(method, url, headers, body))
        val input = upstreamInput ?: throw IOException("Glasses disconnected")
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
            return response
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
            dataAfterReopen?.let { it.countDown(); dataAfterReopen = null }
            synchronized(videoHold) {
                val packet = videoHold.forward(payload) ?: return
                onPictureStart?.let { it(); onPictureStart = null }
                clients.forEach { it.media(channel, packet) }
            }
            return
        }
        if (synchronized(videoHold) { videoHold.passesRtcp }) clients.forEach { it.media(channel, payload) }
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

    private fun pumpUpstream(socket: Socket, input: BufferedInputStream, videoChannel: Int?, arrival: RtpArrivalStats?) {
        var keepConnection = false
        val seen = mutableSetOf<Int>()
        val sources = mutableMapOf<Int, Int>()
        var readyAt = System.nanoTime()
        try {
            while (active.get() && upstream === socket || goodbye?.socket === socket) {
                var first = input.read()
                if (first < 0) break
                if (sources.isNotEmpty() && !startsRtspUnit(input, first)) {
                    val skipped = skipToInterleavedPacket(input, sources)
                    log("glasses sent a cut-off packet; video continues after skipping ${skipped + 1} bytes")
                    first = '$'.code
                }
                if (first == '$'.code) {
                    val header = readRtspBytes(input, 3)
                    val channel = header[0].toInt() and 255
                    val size = ((header[1].toInt() and 255) shl 8) or (header[2].toInt() and 255)
                    val payload = readRtspBytes(input, size)
                    if (channel !in sources) interleavedSource(channel, payload)?.let { sources[channel] = it }
                    onUpstreamMedia(channel, payload, videoChannel, arrival)
                    val throttle = RtspDebugFlags.benchThrottleKbps
                    if (throttle > 0) {
                        val now = System.nanoTime()
                        readyAt = maxOf(readyAt, now - 200_000_000L) + (size + 4) * 8_000_000L / throttle
                        if (readyAt > now) Thread.sleep((readyAt - now) / 1_000_000L)
                    }
                    if (seen.add(channel)) log("first upstream packet channel=$channel bytes=$size")
                    if (com.fersaiyan.cyanbridge.BuildConfig.DEBUG) {
                        val n = channelCounts.merge(channel, 1, Int::plus) ?: 1
                        if (n == 50 || n % 1000 == 0) log("upstream channel=$channel packets=$n (last $size bytes)")
                    }
                } else {
                    val message = readRtspMessage(input, first) ?: break
                    val leaving = goodbye?.takeIf { it.socket === socket }
                    if (leaving != null && message.firstLine.startsWith("RTSP/") && message.header("CSeq") == leaving.teardown.header("CSeq")) break
                    if (videoClosed && message.firstLine.startsWith("RTSP/") && message.header("CSeq") == teardownCSeq) {
                        log("glasses TEARDOWN: ${message.firstLine}")
                        keepConnection = message.isOk
                        break
                    }
                    if (!message.firstLine.startsWith("RTSP/")) {
                        sendUpstream(socket, RtspMessage(listOf("RTSP/1.0 200 OK",
                            "CSeq: ${message.header("CSeq") ?: "0"}")))
                    }
                }
            }
        } catch (error: IOException) {
            if (active.get()) log("glasses stream closed: ${error.message}")
        } finally {
            if (!keepConnection) runCatching { socket.close() }
            synchronized(upstreamLock) {
                if (upstream === socket && videoClosed) {
                    // Quiet video: the viewers wait for reopenVideo.
                    if (!keepConnection) upstream = null
                } else if (upstream === socket) {
                    description = null
                    upstreamSession = null
                    streaming = false
                    upstream = null
                    closeUpstreamUdp()
                    keepalive?.interrupt()
                    clients.forEach { it.close() }
                }
            }
            if (videoClosed) teardownDone.countDown()
            goodbye?.takeIf { it.socket === socket }?.answered?.countDown()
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

        fun replyPlaying(request: RtspMessage) {
            reply(request, headers = listOf("Session: $session", "Range: npt=0.000-"))
            playing = true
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
