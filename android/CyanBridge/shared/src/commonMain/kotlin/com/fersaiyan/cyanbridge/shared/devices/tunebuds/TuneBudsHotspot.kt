package com.fersaiyan.cyanbridge.shared.devices.tunebuds

import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.shared.glasses.GlassesHttpReply
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import com.fersaiyan.cyanbridge.shared.platform.platformElapsedRealtimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** What the glasses' Wi-Fi step needs from the phone. */
interface TuneBudsHotspotPort {
    val isBluetoothConnected: Boolean

    /** Asks the phone to join; null when it accepted, else its reason. */
    suspend fun join(ssid: String, password: String): String?

    /** The phone cannot join by itself: shows the user how to. */
    suspend fun askUserToJoin(ssid: String, password: String)

    /** The phone's Wi-Fi address belongs to the same network as [host]. */
    fun isOnNetworkOf(host: String): Boolean

    /** Null without an answer within a few seconds. */
    suspend fun get(url: String): GlassesHttpReply?

    /** Leaves the glasses' network. */
    suspend fun leave()
}

enum class TuneBudsWifiStep { STARTING, JOINING, REACHING }

/**
 * One use of the glasses' own hotspot, for a media sync or for live video: the phone chooses its name, the glasses
 * open it, the phone joins, and both are always ended again. [close] must follow every open, also a failed or
 * cancelled one.
 */
class TuneBudsHotspot(
    private val session: TuneBudsSession,
    private val port: TuneBudsHotspotPort,
    private val ssid: String,
    private val live: Boolean,
    private val clock: () -> Long = ::platformElapsedRealtimeMillis,
) {
    private var commandSent = false
    private var joinAsked = false

    /** The phone's reason for not joining: the user joins by hand, which takes longer. */
    private var joinError: String? = null

    /** Starts the file server; returns its address once it answers. Throws [TuneBudsWifiException]. */
    suspend fun openFiles(onStep: suspend (TuneBudsWifiStep) -> Unit = {}): String {
        val address = start(onStep, FILES_TIMEOUT_MS) { timeoutMs, connect ->
            TuneBudsFileStartup(session.frames, session::request).open(
                TuneBudsProtocol.WIFI_MODE_GLASSES_HOTSPOT, ssid, PASSWORD,
                timeoutMs = timeoutMs, endpointTimeoutMs = ::waitAfterJoinMs, connect = connect,
            )
        }
        val base = try {
            TuneBudsMedia.normalizeBaseUrl(address)
        } catch (error: IllegalArgumentException) {
            throw failed(TuneBudsWifiProblem.NO_ADDRESS, "unusable address $address", error)
        }
        onStep(TuneBudsWifiStep.REACHING)
        val manifest = TuneBudsMedia.manifestUrl(base)
        reach("no answer from $base") {
            // A home router at the same address answers with a web page.
            port.get(manifest)?.let { !it.body.contains("<html", ignoreCase = true) } == true
        }
        return base
    }

    /** Starts the video; returns its RTSP address once the phone is on that network. Throws [TuneBudsWifiException]. */
    suspend fun openLive(onStep: suspend (TuneBudsWifiStep) -> Unit = {}): String {
        val url = start(onStep, LIVE_TIMEOUT_MS) { timeoutMs, connect ->
            TuneBudsRtspStartup(session.frames, session::request).open(
                ssid, PASSWORD, channel = 0, timeoutMs = timeoutMs, mode = TuneBudsProtocol.WIFI_MODE_GLASSES_HOTSPOT,
                endpointTimeoutMs = ::waitAfterJoinMs, connect = connect,
            )
        }
        onStep(TuneBudsWifiStep.REACHING)
        val host = TuneBudsRtspEndpoint.parse(url).host
        reach("the phone has no address on the network of $host") { port.isOnNetworkOf(host) }
        return url
    }

    /**
     * Closes the glasses' camera, which ends their hotspot and touches no file, then leaves their network. Runs to the
     * end even when the caller was cancelled; does nothing when nothing was started. True when the glasses confirmed.
     */
    suspend fun close(): Boolean = withContext(NonCancellable) {
        if (!commandSent) return@withContext false
        commandSent = false
        val ended = withTimeoutOrNull(CLOSE_TIMEOUT_MS) { closeCamera() } ?: false
        if (!ended) {
            PlatformLogger.w(TAG, "The glasses did not confirm the end of Wi-Fi mode")
            DiagnosticEvents.warn(DiagnosticSubsystem.SYNC, "tunebuds hotspot not closed", mapOf("live" to live.toString()))
        }
        if (joinAsked) {
            joinAsked = false
            port.leave()
        }
        ended
    }

    private suspend fun closeCamera(): Boolean {
        repeat(CLOSE_ATTEMPTS) { attempt ->
            if (!port.isBluetoothConnected) return false
            if (attempt > 0) delay(1_000L)
            try {
                session.closeCamera()
                return true
            } catch (timeout: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // Still sending a file, for example.
                PlatformLogger.w(TAG, "Camera close refused: ${error.message}")
            }
        }
        return false
    }

    private suspend fun start(
        onStep: suspend (TuneBudsWifiStep) -> Unit,
        timeoutMs: Long,
        handshake: suspend (timeoutMs: Long, connect: suspend (String) -> Unit) -> String,
    ): String {
        val state = session.state.value
        if (!port.isBluetoothConnected) throw failed(TuneBudsWifiProblem.NOT_CONNECTED, "no Bluetooth link")
        if (state.isVideoRecording || state.isAudioRecording) throw failed(TuneBudsWifiProblem.RECORDING, "a recording is running")
        if (!state.canOpenHotspot) throw failed(TuneBudsWifiProblem.NO_HOTSPOT, "the glasses report no hotspot of their own")
        val startedAt = clock()
        var openedAt: Long? = null
        onStep(TuneBudsWifiStep.STARTING)
        session.awaitPendingMediaCounts()
        session.clearWifiState()
        commandSent = true
        val address = try {
            handshake(timeoutMs) { name ->
                openedAt = clock()
                onStep(TuneBudsWifiStep.JOINING)
                joinAsked = true
                joinError = port.join(name, PASSWORD)
                joinError?.let { reason ->
                    PlatformLogger.w(TAG, "The phone did not join $name: $reason")
                    port.askUserToJoin(name, PASSWORD)
                }
            }
        } catch (timeout: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            throw if (openedAt == null) {
                failed(TuneBudsWifiProblem.WIFI_FAILED, "the hotspot did not open in time", timeout)
            } else {
                failed(TuneBudsWifiProblem.NO_ADDRESS, "no address in time", timeout)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: TuneBudsWifiException) {
            throw failed(error.problem, error.message.orEmpty(), error)
        } catch (error: Exception) {
            val problem = if (port.isBluetoothConnected) TuneBudsWifiProblem.FAILED else TuneBudsWifiProblem.NOT_CONNECTED
            throw failed(problem, error.message.orEmpty(), error)
        }
        val now = clock()
        DiagnosticEvents.info(
            DiagnosticSubsystem.SYNC,
            "tunebuds hotspot open",
            mapOf(
                "live" to live.toString(),
                "address" to address,
                "open_ms" to ((openedAt ?: now) - startedAt).toString(),
                "join_and_address_ms" to (now - (openedAt ?: now)).toString(),
                "join" to (joinError ?: "accepted"),
            ),
        )
        return address
    }

    private fun waitAfterJoinMs(): Long = if (joinError == null) REACH_TIMEOUT_MS else MANUAL_JOIN_TIMEOUT_MS

    private suspend fun reach(failure: String, isThere: suspend () -> Boolean) {
        val until = clock() + waitAfterJoinMs()
        while (!isThere()) {
            if (session.state.value.wifiState in TuneBudsProtocol.WIFI_FAILURE_STATES) {
                throw failed(TuneBudsWifiProblem.WIFI_FAILED, "the hotspot closed (state ${session.state.value.wifiState})")
            }
            if (clock() >= until) throw failed(TuneBudsWifiProblem.UNREACHABLE, failure + (joinError?.let { "; join: $it" } ?: ""))
            delay(REACH_POLL_MS)
        }
    }

    private fun failed(problem: TuneBudsWifiProblem, detail: String, cause: Throwable? = null): TuneBudsWifiException {
        val state = session.state.value
        DiagnosticEvents.warn(
            DiagnosticSubsystem.SYNC,
            "tunebuds hotspot failed",
            mapOf(
                "live" to live.toString(),
                "step" to problem.name,
                "detail" to detail,
                "wifi_state" to state.wifiState.toString(),
                "wifi_support" to state.wifiSupportMask.toString(),
                "camera_type" to state.cameraCoprocessorType.toString(),
                "battery_pct" to state.batteryPercent.toString(),
            ),
        )
        return TuneBudsWifiException(problem, detail, cause)
    }

    companion object {
        private const val TAG = "TuneBudsHotspot"

        /** The vendor app's fixed password. */
        const val PASSWORD = "12345678"
        const val REACH_TIMEOUT_MS = 30_000L
        const val MANUAL_JOIN_TIMEOUT_MS = 120_000L
        private const val REACH_POLL_MS = 1_000L

        // The whole Bluetooth part, with the phone's join question in it.
        private const val FILES_TIMEOUT_MS = 200_000L
        private const val LIVE_TIMEOUT_MS = 130_000L
        private const val CLOSE_TIMEOUT_MS = 12_000L
        private const val CLOSE_ATTEMPTS = 3

        /**
         * The network name for the glasses with this [identifier]: the vendor app's prefix and twelve hex digits. The
         * same one every time, so that the phone only asks once whether to join.
         */
        fun ssidFor(identifier: String): String =
            "AiGlass" + identifier.uppercase().filter { it in '0'..'9' || it in 'A'..'F' }.takeLast(12).padStart(12, '0')
    }
}
