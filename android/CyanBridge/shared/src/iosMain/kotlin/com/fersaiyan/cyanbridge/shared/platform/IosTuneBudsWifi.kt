package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.ble.IosBleManager
import com.fersaiyan.cyanbridge.shared.ble.IosTuneBudsSession
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsHotspot
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsHotspotPort
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsProtocol
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsWifiException
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsWifiProblem
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsWifiStep
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.glasses.GlassesHttpReply
import com.fersaiyan.cyanbridge.shared.media.video.GlassesLiveVideoSource
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoEndpoint
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoException
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoStep
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoStreamProfile
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.getString

/**
 * The TuneBuds glasses' own hotspot, for the media sync and for live video, one at a time. Android runs the hotspot on
 * the phone or uses Wi-Fi Direct; iPhones can do neither for an app, so the glasses open the network instead.
 */
internal class IosTuneBudsWifi(
    private val tuneBuds: IosTuneBudsSession,
    private val bleManager: IosBleManager,
) {
    private var current: TuneBudsHotspot? = null

    /** The glasses' network name, kept while Bluetooth is gone. */
    var ssid = ""
        private set

    /** The glasses are, or may be, in Wi-Fi mode: their camera belongs to it. */
    val inUse: Boolean get() = current != null

    /** A hotspot to open, or null while the camera is in use ([busyMessage]). Every one must go back to [release]. */
    fun claim(live: Boolean): TuneBudsHotspot? {
        if (current != null || tuneBuds.isCameraBusy) return null
        ssid = TuneBudsHotspot.ssidFor(bleManager.connectedDeviceMac.value.orEmpty())
        return TuneBudsHotspot(tuneBuds.session, Port(), ssid, live).also { current = it }
    }

    /** Why [claim] gave nothing. */
    suspend fun busyMessage(): String =
        getString(if (current == null && tuneBuds.isCameraBusy) Res.string.ios_other_camera_busy else Res.string.i18n_ios_eyevue_wifi_in_use)

    /** Ends Wi-Fi mode and leaves the network, also when opening failed. */
    suspend fun release(hotspot: TuneBudsHotspot) {
        try {
            hotspot.close()
        } finally {
            if (current === hotspot) current = null
        }
    }

    /** The glasses reported that their Wi-Fi went down. */
    val wentDown: Boolean get() = tuneBuds.state.value.wifiState in TuneBudsProtocol.WIFI_FAILURE_STATES

    /** What the user reads when [problem] ended the step. */
    suspend fun message(problem: TuneBudsWifiProblem): String = when (problem) {
        TuneBudsWifiProblem.NOT_CONNECTED -> getString(Res.string.i18n_ios_eyevue_not_connected)
        TuneBudsWifiProblem.RECORDING -> getString(Res.string.i18n_ios_eyevue_wifi_recording)
        TuneBudsWifiProblem.LOW_BATTERY -> getString(Res.string.ios_other_wifi_low_battery)
        TuneBudsWifiProblem.BUSY -> getString(Res.string.i18n_ios_eyevue_wifi_refused)
        TuneBudsWifiProblem.NO_HOTSPOT -> getString(Res.string.ios_other_no_hotspot)
        TuneBudsWifiProblem.NO_LIVE_VIDEO -> getString(Res.string.ios_other_no_live_video)
        TuneBudsWifiProblem.WIFI_FAILED, TuneBudsWifiProblem.FAILED -> getString(Res.string.i18n_ios_eyevue_wifi_no_name)
        TuneBudsWifiProblem.NO_ADDRESS, TuneBudsWifiProblem.UNREACHABLE ->
            getString(Res.string.i18n_ios_eyevue_wifi_unreachable, ssid)
    }

    val network = IosGlassesNetwork(HTTP_HEADERS)

    private inner class Port : TuneBudsHotspotPort {
        override val isBluetoothConnected: Boolean get() = bleManager.isConnected()

        override suspend fun join(ssid: String, password: String): String? = network.join(ssid, password)

        override suspend fun askUserToJoin(ssid: String, password: String) = network.askUserToJoin(ssid, password)

        override fun isOnNetworkOf(host: String): Boolean = network.isOnNetworkOf(host)

        override suspend fun get(url: String): GlassesHttpReply? = network.get(url)

        override suspend fun leave() = network.leave()
    }

    companion object {
        /** What the vendor app sends with every request. */
        val HTTP_HEADERS = mapOf("Connection" to "close", "User-Agent" to "TSClient/1.0")
    }
}

/** Live video of TuneBuds glasses over their hotspot (Android: TuneBudsLiveConnection over the phone's). */
internal class IosTuneBudsLiveVideo(
    private val tuneBuds: IosTuneBudsSession,
    private val bleManager: IosBleManager,
    private val wifi: IosTuneBudsWifi,
    /** The glasses answered that they have no live video. Called once the attempt has ended. */
    private val onUnsupported: () -> Unit,
) : GlassesLiveVideoSource {
    private var hotspot: TuneBudsHotspot? = null
    private var unsupported = false

    override suspend fun open(onStep: (LiveVideoStep) -> Unit): LiveVideoEndpoint {
        val claimed = wifi.claim(live = true) ?: throw LiveVideoException(wifi.busyMessage())
        hotspot = claimed
        val url = try {
            claimed.openLive { step ->
                onStep(
                    when (step) {
                        TuneBudsWifiStep.STARTING -> LiveVideoStep.STARTING_GLASSES
                        TuneBudsWifiStep.JOINING -> LiveVideoStep.JOINING_WIFI
                        TuneBudsWifiStep.REACHING -> LiveVideoStep.OPENING_STREAM
                    },
                )
            }
        } catch (failure: TuneBudsWifiException) {
            unsupported = failure.problem == TuneBudsWifiProblem.NO_LIVE_VIDEO
            throw LiveVideoException(wifi.message(failure.problem), detail = "${failure.problem}: ${failure.message}", cause = failure)
        }
        return LiveVideoEndpoint(urls = listOf(url), profile = LiveVideoStreamProfile.TUNEBUDS)
    }

    override suspend fun close() {
        val opened = hotspot ?: return
        hotspot = null
        wifi.release(opened)
        if (unsupported) {
            unsupported = false
            onUnsupported()
        }
    }

    /** As on Android the Wi-Fi state ends it; a short Bluetooth gap does not, but without Bluetooth it cannot be stopped. */
    override suspend fun awaitFailure(): LiveVideoException {
        while (true) {
            tuneBuds.state.first { wifi.wentDown || !bleManager.isConnected() }
            if (wifi.wentDown) {
                return LiveVideoException(wifi.message(TuneBudsWifiProblem.WIFI_FAILED), detail = "Wi-Fi state ${tuneBuds.state.value.wifiState}")
            }
            val back = withTimeoutOrNull(LINK_GAP_MS) { while (!bleManager.isConnected()) delay(500L) } != null
            if (!back) return LiveVideoException(getString(Res.string.i18n_ios_eyevue_not_connected), detail = "Bluetooth link lost")
        }
    }

    private companion object {
        const val LINK_GAP_MS = 10_000L
    }
}
