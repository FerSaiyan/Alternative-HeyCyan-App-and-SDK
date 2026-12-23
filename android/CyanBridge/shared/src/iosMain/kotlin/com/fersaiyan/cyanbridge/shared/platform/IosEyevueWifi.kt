package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.ble.IosEyevueSession
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueHotspot
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueHotspotPort
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueMediaProfile
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueProtocol
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueWifiException
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueWifiProblem
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueWifiStart
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueWifiStep
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.media.video.GlassesLiveVideoSource
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoEndpoint
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoException
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoStep
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoStreamProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.getString

/**
 * The EyeVue glasses' own hotspot on iOS, for the media sync and for live video, one at a time. Android uses Wi-Fi
 * Direct for most models; iPhones have no Wi-Fi Direct, so the glasses are asked for their hotspot instead.
 */
internal class IosEyevueWifi(private val session: IosEyevueSession) {
    private var current: EyevueHotspot? = null

    /** The glasses are, or may be, in Wi-Fi mode: their camera belongs to it. */
    val inUse: Boolean get() = current != null

    /** A hotspot to open, or null while another one is in use. Every one must go back to [release]. */
    fun claim(live: Boolean): EyevueHotspot? =
        if (current != null) null else EyevueHotspot(Port(), live).also { current = it }

    /** Ends Wi-Fi mode and leaves the network, also when opening failed. True when the glasses were sent [packet]. */
    suspend fun release(hotspot: EyevueHotspot, packet: ByteArray = EyevueProtocol.buildFinishTransferPacket()): Boolean =
        try {
            hotspot.close(packet)
        } finally {
            if (current === hotspot) current = null
        }

    suspend fun profile(): EyevueMediaProfile = EyevueMediaProfile.fromProject(session.project())

    /** What the user reads when [failure] ended the step. */
    suspend fun message(failure: EyevueWifiException): String = when (failure.problem) {
        EyevueWifiProblem.NOT_CONNECTED -> getString(Res.string.i18n_ios_eyevue_not_connected)
        EyevueWifiProblem.RECORDING -> getString(Res.string.i18n_ios_eyevue_wifi_recording)
        EyevueWifiProblem.LOW_BATTERY ->
            getString(Res.string.i18n_ios_eyevue_wifi_low_battery, session.state.value.batteryPercent ?: 0)
        EyevueWifiProblem.REFUSED -> getString(Res.string.i18n_ios_eyevue_wifi_refused)
        EyevueWifiProblem.NO_NAME -> getString(Res.string.i18n_ios_eyevue_wifi_no_name)
        EyevueWifiProblem.UNREACHABLE -> getString(Res.string.i18n_ios_eyevue_wifi_unreachable, failure.ssid.orEmpty())
    }

    /** The body of a successful GET, or null: any error, or no answer within [GET_TIMEOUT_MS]. */
    suspend fun get(url: String): String? = try {
        withTimeoutOrNull(GET_TIMEOUT_MS) { http.get(url) }?.takeIf { it.isSuccessful }?.body
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        null
    }

    private val http = PlatformHttpClient()

    private inner class Port : EyevueHotspotPort {
        private val network: IosWifiP2pManager? =
            if (CyanBridgeServices.isInitialized()) CyanBridgeServices.wifiP2pManager as? IosWifiP2pManager else null

        override val batteryPercent: Int? get() = session.state.value.batteryPercent
        override val isRecording: Boolean get() = session.state.value.isRecording

        override suspend fun startHotspot(live: Boolean): EyevueWifiStart = session.startHotspot(live)

        override suspend fun endHotspot(packet: ByteArray): Boolean = session.endWifi(packet)

        override suspend fun join(ssid: String, password: String): String? {
            val wifi = network ?: return "Wi-Fi is not available"
            var error: String? = "no answer to the join question"
            withTimeoutOrNull(JOIN_TIMEOUT_MS) { error = wifi.requestHotspotJoin(ssid, password) }
            if (error == null) wifi.markConnected()
            return error
        }

        override suspend fun askUserToJoin(ssid: String, password: String) = IosMediaPlatform.showCopyAlert(
            title = getString(Res.string.i18n_ios_glasses_join_wifi_title),
            message = getString(Res.string.i18n_ios_eyevue_join_instructions, ssid, password),
            copyTitle = getString(Res.string.i18n_ios_glasses_copy_password),
            copyValue = password,
        )

        override fun gatewayGuess(): String? {
            val address = IosNetworkInterfaces.wifiIpv4()
            return HeyCyanHotspotPlan.gatewayGuess(address?.address, address?.netmask)
        }

        override suspend fun get(url: String): String? = this@IosEyevueWifi.get(url)

        override suspend fun leave() {
            network?.disconnect()
        }
    }

    private companion object {
        /** The user has to answer iOS's "Join Wi-Fi network?" in it. */
        const val JOIN_TIMEOUT_MS = 45_000L
        const val GET_TIMEOUT_MS = 8_000L
    }
}

/** Live video of EyeVue glasses over their hotspot (Android: EyevueGlassesLiveConnection). */
internal class IosEyevueLiveVideo(
    private val session: IosEyevueSession,
    private val wifi: IosEyevueWifi,
) : GlassesLiveVideoSource {
    private var hotspot: EyevueHotspot? = null

    override suspend fun open(onStep: (LiveVideoStep) -> Unit): LiveVideoEndpoint {
        if (!session.state.value.isConnected) throw LiveVideoException(getString(Res.string.i18n_ios_eyevue_not_connected))
        val claimed = wifi.claim(live = true) ?: throw LiveVideoException(getString(Res.string.i18n_ios_eyevue_wifi_in_use))
        hotspot = claimed
        val link = try {
            claimed.open(wifi.profile()) { step, _ ->
                onStep(
                    when (step) {
                        EyevueWifiStep.STARTING -> LiveVideoStep.STARTING_GLASSES
                        EyevueWifiStep.JOINING -> LiveVideoStep.JOINING_WIFI
                        EyevueWifiStep.REACHING -> LiveVideoStep.OPENING_STREAM
                    },
                )
            }
        } catch (failure: EyevueWifiException) {
            throw LiveVideoException(wifi.message(failure), detail = "${failure.problem}: ${failure.message}", cause = failure)
        }
        return LiveVideoEndpoint(
            urls = listOf(link.profile.liveStreamUrl),
            profile = LiveVideoStreamProfile.EYEVUE,
            ssid = link.ssid,
        )
    }

    override suspend fun close() {
        val opened = hotspot ?: return
        hotspot = null
        wifi.release(opened)
    }

    /** The video itself survives a short Bluetooth gap; without Bluetooth for longer it could not be stopped any more. */
    override suspend fun awaitFailure(): LiveVideoException {
        while (true) {
            session.state.first { !it.isConnected }
            val back = withTimeoutOrNull(LINK_GAP_MS) { session.state.first { it.isConnected } } != null
            if (!back) return LiveVideoException(getString(Res.string.i18n_ios_eyevue_not_connected), detail = "Bluetooth link lost")
            delay(1_000L)
        }
    }

    private companion object {
        const val LINK_GAP_MS = 10_000L
    }
}
