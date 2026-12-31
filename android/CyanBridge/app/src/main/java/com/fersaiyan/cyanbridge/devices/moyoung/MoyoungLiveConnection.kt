package com.fersaiyan.cyanbridge.devices.moyoung

import android.content.Context
import android.util.Log
import com.fersaiyan.cyanbridge.media.rtsp.GlassesLiveConnection
import com.fersaiyan.cyanbridge.media.rtsp.GlassesRtspRelay
import com.fersaiyan.cyanbridge.media.rtsp.RtspDebugFlags
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsRtspEndpoint
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungLiveUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

/** MoYoung's live video: the glasses' own Wi-Fi (command 2/13), then their RTSP address (4/4), through the shared relay. */
internal class MoyoungLiveConnection(context: Context, private val manager: MoyoungW620Manager) : GlassesLiveConnection {
    private val appContext = context.applicationContext
    override var rtspRelay: GlassesRtspRelay? = null
        private set
    private var commandAttempted = false

    override suspend fun open(onStatus: (String, String) -> Unit): String {
        if (!manager.isConnected()) throw IOException("MoYoung Bluetooth is not connected")
        onStatus("Starting live mode", "The glasses open their Wi-Fi; accept Android's question to join it")
        commandAttempted = true
        val base = manager.openLive(MoyoungW620Manager.wifiCredentials(appContext))
        Log.i(TAG, "Live address of the glasses: $base")
        onStatus("Starting stream", "Waiting for the glasses' video server")
        val url = findStream(MoyoungLiveUrl.candidates(base) ?: throw IOException("The glasses gave no live video address: $base"))
        if (RtspDebugFlags.direct()) {
            Log.i(TAG, "Debug: playing $url directly, no relay")
            return url
        }
        val endpoint = TuneBudsRtspEndpoint.parse(url)
        val proxy = GlassesRtspRelay(
            endpoint.host, endpoint.port, streamPath = endpoint.path,
            upstreamPlayRange = null,
            log = { Log.i("MoyoungRtspRelay", it) },
            videoOnly = !RtspDebugFlags.allTracks(),
            appendTrackControl = true,
            preferUdp = RtspDebugFlags.preferUdp(),
        )
        rtspRelay = proxy
        proxy.startWhenPortFree()
        return GlassesRtspRelay.URL
    }

    override suspend fun awaitFailure(): Throwable {
        manager.liveRunning.first { !it }
        return IOException("The glasses ended the live video, or their Bluetooth or Wi-Fi disconnected")
    }

    override suspend fun close() {
        rtspRelay?.stop()
        rtspRelay = null
        if (commandAttempted) manager.closeLive()
        commandAttempted = false
    }

    /**
     * Waits for the video server, which starts after the Wi-Fi, and picks the address it knows: the SDK adds a slash to
     * what the glasses sent.
     */
    private suspend fun findStream(urls: List<String>): String = withContext(Dispatchers.IO) {
        var answered = false
        repeat(SERVER_ATTEMPTS) { attempt ->
            if (attempt > 0) delay(SERVER_RETRY_MS)
            for (url in urls) {
                val status = try {
                    describe(url)
                } catch (error: IOException) {
                    Log.d(TAG, "Video server not ready: ${error.message}")
                    break
                }
                answered = true
                Log.i(TAG, "DESCRIBE $url -> $status")
                if (status == RTSP_OK) return@withContext url
            }
        }
        if (!answered) throw IOException("The glasses' video server did not answer")
        urls.first()
    }

    /** The RTSP status of [url]; null for an answer that is not RTSP. */
    private fun describe(url: String): Int? = Socket().use { socket ->
        val endpoint = TuneBudsRtspEndpoint.parse(url)
        socket.connect(InetSocketAddress(endpoint.host, endpoint.port), SERVER_TIMEOUT_MS)
        socket.soTimeout = SERVER_TIMEOUT_MS
        socket.getOutputStream().write("DESCRIBE $url RTSP/1.0\r\nCSeq: 1\r\nAccept: application/sdp\r\n\r\n".encodeToByteArray())
        val line = socket.getInputStream().bufferedReader().readLine() ?: throw IOException("closed without an answer")
        line.takeIf { it.startsWith("RTSP/") }?.split(' ')?.getOrNull(1)?.toIntOrNull()
    }

    private companion object {
        const val TAG = "MoyoungLive"
        const val RTSP_OK = 200
        const val SERVER_ATTEMPTS = 12
        const val SERVER_RETRY_MS = 500L
        const val SERVER_TIMEOUT_MS = 2_000
    }
}
