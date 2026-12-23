package com.fersaiyan.cyanbridge.shared.devices.eyevue

import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import com.fersaiyan.cyanbridge.shared.platform.platformElapsedRealtimeMillis
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the glasses' Wi-Fi step needs from the platform. */
interface EyevueHotspotPort {
    val batteryPercent: Int?
    val isRecording: Boolean

    /** [EyevueSession.startHotspot]. */
    suspend fun startHotspot(live: Boolean): EyevueWifiStart

    /** Sends the 0x44 packet that ends Wi-Fi mode on the glasses. */
    suspend fun endHotspot(packet: ByteArray): Boolean

    /** Asks the phone to join; null when it accepted, else its reason. */
    suspend fun join(ssid: String, password: String): String?

    /** The phone cannot join by itself: shows the user how to. */
    suspend fun askUserToJoin(ssid: String, password: String)

    /** The first address of the Wi-Fi network the phone is on now, where a hotspot usually is. */
    fun gatewayGuess(): String?

    /** The body of a successful GET, or null (any error, or no answer within a few seconds). */
    suspend fun get(url: String): String?

    /** Leaves the glasses' network. */
    suspend fun leave()
}

enum class EyevueWifiProblem { NOT_CONNECTED, RECORDING, LOW_BATTERY, REFUSED, NO_NAME, UNREACHABLE }

class EyevueWifiException(val problem: EyevueWifiProblem, val ssid: String? = null, detail: String) : Exception(detail)

enum class EyevueWifiStep { STARTING, JOINING, REACHING }

/** The phone is on the glasses' network and they answer at [profile]'s address. */
class EyevueHotspotLink(val ssid: String, val profile: EyevueMediaProfile)

/**
 * One use of the glasses' own hotspot, for a media sync or for live video: turn it on over Bluetooth, join it, find the
 * glasses on it, and always end both again. [close] must follow every [open], also a failed or cancelled one.
 */
class EyevueHotspot(
    private val port: EyevueHotspotPort,
    private val live: Boolean,
    private val clock: () -> Long = ::platformElapsedRealtimeMillis,
) {
    private var commandSent = false
    private var joinAsked = false

    /** Throws [EyevueWifiException] with the step that failed. */
    suspend fun open(profile: EyevueMediaProfile, onStep: suspend (EyevueWifiStep, String?) -> Unit = { _, _ -> }): EyevueHotspotLink {
        if (port.isRecording) throw problem(EyevueWifiProblem.RECORDING, "a recording is running")
        val startedAt = clock()
        onStep(EyevueWifiStep.STARTING, null)
        commandSent = true
        val ssid = hotspotName()
        val namedAt = clock()

        onStep(EyevueWifiStep.JOINING, ssid)
        joinAsked = true
        val joinError = port.join(ssid, PASSWORD)
        if (joinError != null) {
            PlatformLogger.w(TAG, "The phone did not join $ssid: $joinError")
            port.askUserToJoin(ssid, PASSWORD)
        }
        onStep(EyevueWifiStep.REACHING, ssid)
        val joinedAt = clock()
        val found = reach(
            profile.onHotspot(),
            timeoutMs = if (joinError == null) REACH_TIMEOUT_MS else MANUAL_JOIN_TIMEOUT_MS,
        ) ?: throw problem(EyevueWifiProblem.UNREACHABLE, "no answer on $ssid" + (joinError?.let { "; join: $it" } ?: ""), ssid)
        DiagnosticEvents.info(
            DiagnosticSubsystem.SYNC,
            "eyevue hotspot open",
            mapOf(
                "live" to live.toString(),
                "address" to found.baseIp,
                "name_ms" to (namedAt - startedAt).toString(),
                "join_ms" to (joinedAt - namedAt).toString(),
                "reach_ms" to (clock() - joinedAt).toString(),
            ),
        )
        return EyevueHotspotLink(ssid, found)
    }

    /**
     * Ends Wi-Fi mode on the glasses with [packet] (the default keeps all their files), then leaves their network.
     * Runs to the end even when the caller was cancelled; does nothing when [open] never got to a command. True when the
     * glasses were sent [packet].
     */
    suspend fun close(packet: ByteArray = EyevueProtocol.buildFinishTransferPacket()): Boolean = withContext(NonCancellable) {
        if (!commandSent) return@withContext false
        commandSent = false
        val ended = port.endHotspot(packet)
        if (!ended) PlatformLogger.w(TAG, "The glasses did not get the end of Wi-Fi mode")
        if (joinAsked) {
            joinAsked = false
            port.leave()
        }
        ended
    }

    private suspend fun hotspotName(): String {
        var start = port.startHotspot(live)
        if (start == EyevueWifiStart.Refused && !batteryTooLow) {
            // The camera side can still be on from an interrupted transfer: end that (no file is touched), ask once more.
            PlatformLogger.w(TAG, "The glasses refused Wi-Fi mode; ending the previous one and asking again")
            port.endHotspot(EyevueProtocol.buildFinishTransferPacket())
            delay(CAMERA_OFF_WAIT_MS)
            start = port.startHotspot(live)
        }
        return when (start) {
            is EyevueWifiStart.Name -> start.ssid
            EyevueWifiStart.Refused ->
                throw problem(if (batteryTooLow) EyevueWifiProblem.LOW_BATTERY else EyevueWifiProblem.REFUSED, "Wi-Fi mode refused")
            EyevueWifiStart.NoAnswer -> throw problem(EyevueWifiProblem.NO_NAME, "no network name")
            EyevueWifiStart.NotSent -> throw problem(EyevueWifiProblem.NOT_CONNECTED, "the Wi-Fi command was not sent")
        }
    }

    private val batteryTooLow: Boolean get() = (port.batteryPercent ?: 100) <= LOWEST_REFUSED_BATTERY_PERCENT

    /** Asks every possible address at once, again and again, until the glasses answer. */
    private suspend fun reach(profile: EyevueMediaProfile, timeoutMs: Long): EyevueMediaProfile? {
        if (live && profile.liveControlUrl == null) {
            // These models have no page that says they are ready; the video itself is the test.
            delay(NO_CHECK_SETTLE_MS)
            return profile
        }
        val until = clock() + timeoutMs
        while (true) {
            val candidates = if (profile.isTSeries) {
                listOf(profile)
            } else {
                listOfNotNull(profile.baseIp, DIRECT_IP, port.gatewayGuess()).distinct().map { profile.copy(baseIp = it) }
            }
            channelFlow {
                candidates.forEach { candidate -> launch { if (answers(candidate)) send(candidate) } }
            }.firstOrNull()?.let { return it }
            if (clock() >= until) return null
            delay(REACH_POLL_MS)
        }
    }

    /** Live: this request also starts the stream. A home router at the same address does not answer like the glasses. */
    private suspend fun answers(candidate: EyevueMediaProfile): Boolean {
        val body = port.get(if (live) checkNotNull(candidate.liveControlUrl) else candidate.manifestUrl) ?: return false
        return if (candidate.isTSeries) body.trimStart().startsWith("{") else !body.contains("<html", ignoreCase = true)
    }

    private fun problem(problem: EyevueWifiProblem, detail: String, ssid: String? = null): EyevueWifiException {
        DiagnosticEvents.warn(
            DiagnosticSubsystem.SYNC,
            "eyevue hotspot failed",
            mapOf("live" to live.toString(), "step" to problem.name, "detail" to detail, "battery_pct" to port.batteryPercent.toString()),
        )
        return EyevueWifiException(problem, ssid, detail)
    }

    companion object {
        private const val TAG = "EyevueHotspot"

        /** The same for every EyeVue model. */
        const val PASSWORD = "12345678"

        /** At or below this the glasses refuse to start their Wi-Fi. */
        const val LOWEST_REFUSED_BATTERY_PERCENT = 19
        private const val DIRECT_IP = "192.168.49.207"
        const val CAMERA_OFF_WAIT_MS = 2_500L
        const val REACH_TIMEOUT_MS = 30_000L
        const val MANUAL_JOIN_TIMEOUT_MS = 120_000L
        const val REACH_POLL_MS = 1_000L
        private const val NO_CHECK_SETTLE_MS = 2_000L
    }
}
