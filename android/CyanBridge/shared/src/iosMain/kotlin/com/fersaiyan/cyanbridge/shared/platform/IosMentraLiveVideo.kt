package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.ble.SdkGlassesActions
import com.fersaiyan.cyanbridge.shared.ble.SdkGlassesBridge
import com.fersaiyan.cyanbridge.shared.ble.awaitPerform
import com.fersaiyan.cyanbridge.shared.devices.mentra.MentraStreamUrls
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.live.video.IosIncomingServer
import com.fersaiyan.cyanbridge.shared.media.rtmp.RtmpVideoReceiver
import com.fersaiyan.cyanbridge.shared.media.video.GlassesLiveVideoSource
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoEndpoint
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoException
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoNetwork
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoStep
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoStreamProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.getString
import platform.Foundation.NSUUID

/**
 * Mentra Live's camera on iPhone (Android MentraLiveStreamConnection): the glasses publish RTMP to a receiver on the
 * phone, over the Wi-Fi network both are in, or else over the glasses' own hotspot. Video only, the glasses' microphone
 * stays free. The caller holds the exclusive glasses session; main thread.
 */
internal class IosMentraLiveVideo(
    private val bridge: () -> SdkGlassesBridge?,
    private val isConnected: () -> Boolean,
    private val isRecording: () -> Boolean,
    private val isSyncing: () -> Boolean,
) : GlassesLiveVideoSource {
    private val network = IosGlassesNetwork()
    private var receiver: RtmpVideoReceiver? = null
    private var streamAsked = false
    private var hotspotOurs = false
    private var joinAsked = false

    override suspend fun open(onStep: (LiveVideoStep) -> Unit): LiveVideoEndpoint {
        val glasses = bridge()?.takeIf { isConnected() } ?: throw LiveVideoException(getString(Res.string.i18n_ios_eyevue_not_connected))
        if (isRecording()) throw LiveVideoException(getString(Res.string.i18n_ios_eyevue_wifi_recording))
        if (isSyncing()) throw LiveVideoException(getString(Res.string.i18n_ios_eyevue_wifi_in_use))
        // iOS only joins a hotspot for the app on the screen.
        if (IosBackgroundExecution.isInBackground) throw LiveVideoException(getString(Res.string.ios_heycyan_live_foreground))

        onStep(LiveVideoStep.STARTING_GLASSES)
        val shared = sharedNetworkAddress(glasses)
        val address = shared ?: joinHotspot(glasses, onStep)

        onStep(LiveVideoStep.OPENING_STREAM)
        val key = NSUUID().UUIDString.replace("-", "")
        val server = try {
            IosIncomingServer(address, DEFAULT_PORT)
        } catch (error: IllegalStateException) {
            throw LiveVideoException(getString(Res.string.ios_more_mentra_video_failed), error.message)
        }
        // Before the glasses are asked: they only report "streaming" once the phone has answered them.
        receiver = RtmpVideoReceiver(server, key, receiverScope, log = { PlatformLogger.i(TAG, it) }).also { it.start() }
        val url = MentraStreamUrls.previewPublishUrl(address, server.port, key)
        PlatformLogger.i(TAG, "Asking Mentra Live to stream to ${MentraStreamUrls.redacted(url)}")
        streamAsked = true
        val state = glasses.awaitPerform(SdkGlassesActions.START_STREAM, url)
            .getOrElse { throw LiveVideoException(getString(Res.string.ios_more_mentra_video_failed), "start stream: ${it.message}") }
        PlatformLogger.i(TAG, "Mentra Live stream: $state")
        return LiveVideoEndpoint(
            urls = listOf(MentraStreamUrls.redacted(url)),
            profile = LiveVideoStreamProfile.MENTRA_LIVE,
            network = if (shared != null) LiveVideoNetwork.SHARED_NETWORK else LiveVideoNetwork.GLASSES_HOTSPOT,
            incoming = receiver,
        )
    }

    /** The phone's address when the glasses are in the same Wi-Fi network; no hotspot is needed then. */
    private suspend fun sharedNetworkAddress(glasses: SdkGlassesBridge): String? {
        val theirs = glasses.awaitPerform(SdkGlassesActions.WIFI_ADDRESS).getOrNull()?.takeIf { it.isNotBlank() } ?: return null
        return IosNetworkInterfaces.wifiIpv4()?.address?.takeIf { network.isOnNetworkOf(theirs) }
    }

    /** Turns the glasses' hotspot on, joins it, and returns the phone's address in it. */
    private suspend fun joinHotspot(glasses: SdkGlassesBridge, onStep: (LiveVideoStep) -> Unit): String {
        // A missing reply does not prove that the hotspot stayed off.
        hotspotOurs = true
        val reply = glasses.awaitPerform(SdkGlassesActions.HOTSPOT_ON)
            .getOrElse { throw LiveVideoException(getString(Res.string.i18n_ios_eyevue_wifi_no_name), it.message) }
        val parts = reply.split('\n')
        if (parts.size != 4) throw LiveVideoException(getString(Res.string.i18n_ios_eyevue_wifi_no_name), "unusable hotspot reply")
        val (ssid, password, theirs, wasOff) = parts
        hotspotOurs = wasOff == "1"
        if (hotspotOurs) delay(BROADCAST_DELAY_MS)

        onStep(LiveVideoStep.JOINING_WIFI)
        joinAsked = true
        network.join(ssid, password)?.let { error ->
            throw LiveVideoException(getString(Res.string.ios_heycyan_live_join_failed, ssid), error)
        }
        // iOS accepts the join before the phone has its address in the network.
        val address = withTimeoutOrNull(ADDRESS_TIMEOUT_MS) {
            while (!network.isOnNetworkOf(theirs)) delay(200L)
            IosNetworkInterfaces.wifiIpv4()?.address
        }
        return address ?: throw LiveVideoException(getString(Res.string.ios_heycyan_live_join_failed, ssid), "no address in the glasses' network")
    }

    override suspend fun close() {
        if (streamAsked) {
            streamAsked = false
            val stopped = withTimeoutOrNull(STOP_TIMEOUT_MS) { bridge()?.takeIf { isConnected() }?.awaitPerform(SdkGlassesActions.STOP_STREAM) }
            PlatformLogger.i(TAG, "Mentra Live stream stop: ${stopped?.fold({ it }, { "failed: ${it.message}" }) ?: "not sent"}")
        }
        receiver?.close()
        receiver = null
        if (hotspotOurs) {
            hotspotOurs = false
            val off = withTimeoutOrNull(HOTSPOT_OFF_TIMEOUT_MS) { bridge()?.takeIf { isConnected() }?.awaitPerform(SdkGlassesActions.HOTSPOT_OFF) }
            if (off?.isSuccess != true) PlatformLogger.w(TAG, "The glasses hotspot was not turned off: ${off?.exceptionOrNull()?.message ?: "no answer"}")
        }
        if (joinAsked) {
            joinAsked = false
            network.leave()
        }
    }

    override suspend fun awaitFailure(): LiveVideoException {
        while (isConnected()) delay(1_000L)
        return LiveVideoException(getString(Res.string.ios_heycyan_live_lost), "Mentra Live disconnected")
    }

    private companion object {
        const val TAG = "GlassesLiveVideo"
        const val DEFAULT_PORT = 1935
        const val BROADCAST_DELAY_MS = 3_000L
        const val ADDRESS_TIMEOUT_MS = 10_000L

        // Together below the 20 s the caller gives close().
        const val STOP_TIMEOUT_MS = 9_000L
        const val HOTSPOT_OFF_TIMEOUT_MS = 9_000L

        @OptIn(ExperimentalCoroutinesApi::class)
        val receiverScope = CoroutineScope(Dispatchers.Default.limitedParallelism(1))
    }
}
