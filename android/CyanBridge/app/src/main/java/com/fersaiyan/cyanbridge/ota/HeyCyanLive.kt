package com.fersaiyan.cyanbridge.ota

import android.os.SystemClock
import android.util.Log
import com.fersaiyan.cyanbridge.glasses.GlassesSession
import com.fersaiyan.cyanbridge.glasses.GlassesSessionCoordinator
import com.fersaiyan.cyanbridge.glasses.GlassesSessionLease
import com.fersaiyan.cyanbridge.media.rtsp.GlassesRtspRelay
import com.fersaiyan.cyanbridge.shared.glasses.HeyCyanCommands
import com.fersaiyan.cyanbridge.shared.glasses.HeyCyanLiveMode
import com.oudmon.ble.base.bluetooth.BleOperateManager
import com.oudmon.ble.base.communication.LargeDataHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** The HeyCyan glasses' live mode as every HeyCyan stream of this process shares it. Main thread. */
internal object HeyCyanLive {
    /**
     * Replies come from [onFrame], not from the SDK's callback: that one belongs to whoever sent the last command, and
     * other commands go out while the glasses still start.
     */
    val mode = HeyCyanLiveMode(
        clockMs = SystemClock::elapsedRealtime,
        isConnected = { BleOperateManager.getInstance().isConnected },
        sendStart = { LargeDataHandler.getInstance().glassesControl(HeyCyanCommands.LIVE_START_WIFI_DIRECT) { _, _ -> } },
        sendStop = { LargeDataHandler.getInstance().glassesControl(HeyCyanCommands.LIVE_STOP) { _, _ -> } },
        log = { Log.i("LivePreview", it) },
    )

    /** Streams that are ending, up to the end of Wi-Fi Direct: the glasses are still held, but free in a moment. */
    private var ending = 0
    val isEnding: Boolean get() = ending > 0

    fun onEnding() {
        ending++
    }

    fun onEnded() {
        ending--
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    fun onFrame(frame: ByteArray) = mode.onFrame(frame)

    /** The glasses connected again and accept commands. */
    fun onGlassesReady() {
        scope.launch { mode.onReconnected() }
    }

    /**
     * The one end of a HeyCyan stream, however it came: the glasses answer the last video change, the RTSP session ends,
     * live mode ends and is answered, and only then [removeWifi]. [relay] is already told to stop.
     */
    suspend fun end(relay: GlassesRtspRelay?, live: HeyCyanLiveMode = mode, removeWifi: () -> Unit) = withContext(NonCancellable) {
        try {
            if (relay != null) withContext(Dispatchers.IO) { relay.awaitStopped() }
            live.stop()
        } finally {
            removeWifi()
        }
    }

    /** The glasses for a new stream; waits while the last one is still ending. Null when something else has them. */
    suspend fun acquireGlasses(): GlassesSessionLease? {
        GlassesSessionCoordinator.tryAcquireLease(GlassesSession.LIVE_PREVIEW)?.let { return it }
        if (!isEnding) return null
        return withTimeoutOrNull(END_LIMIT_MS) {
            while (true) {
                delay(POLL_MS)
                GlassesSessionCoordinator.tryAcquireLease(GlassesSession.LIVE_PREVIEW)?.let { return@withTimeoutOrNull it }
                val holder = GlassesSessionCoordinator.currentSession()
                if (holder != null && holder != GlassesSession.LIVE_PREVIEW) break
            }
            null
        }
    }

    /** The glasses' start and stop at their slowest, and the end of Wi-Fi Direct. */
    const val END_LIMIT_MS = 30_000L
    private const val POLL_MS = 100L
}
