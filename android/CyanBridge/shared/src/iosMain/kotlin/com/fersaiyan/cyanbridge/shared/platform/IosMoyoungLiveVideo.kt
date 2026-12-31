package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.ble.SdkGlassesActions
import com.fersaiyan.cyanbridge.shared.ble.SdkGlassesBridge
import com.fersaiyan.cyanbridge.shared.ble.awaitPerform
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungLiveUrl
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungSyncTexts
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungWifiRefusal
import com.fersaiyan.cyanbridge.shared.media.video.GlassesLiveVideoSource
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoEndpoint
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoException
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoStep
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoStreamProfile
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.getString

/**
 * The camera of MoYoung / W620 glasses on iPhone (Android MoyoungLiveConnection): the glasses open their access point as for
 * a media sync ([IosMoyoungMediaSync]) and report the address of their RTSP server. Main thread; the caller holds the
 * exclusive glasses session. Not tried on real glasses yet.
 */
internal class IosMoyoungLiveVideo(
    private val bridge: () -> SdkGlassesBridge?,
    private val isConnected: () -> Boolean,
    private val isRecording: () -> Boolean,
    private val isSyncing: () -> Boolean,
) : GlassesLiveVideoSource {
    private val network = IosGlassesNetwork()
    private var liveAsked = false
    private var joinAsked = false

    override suspend fun open(onStep: (LiveVideoStep) -> Unit): LiveVideoEndpoint {
        val glasses = bridge()?.takeIf { isConnected() } ?: throw LiveVideoException(getString(Res.string.i18n_ios_eyevue_not_connected))
        if (isRecording()) throw LiveVideoException(getString(Res.string.i18n_ios_eyevue_wifi_recording))
        if (isSyncing()) throw LiveVideoException(getString(Res.string.i18n_ios_eyevue_wifi_in_use))
        // iOS only joins a hotspot for the app on the screen.
        if (IosBackgroundExecution.isInBackground) throw LiveVideoException(getString(Res.string.ios_heycyan_live_foreground))

        onStep(LiveVideoStep.STARTING_GLASSES)
        val (ssid, password) = moyoungWifiCredentials()
        liveAsked = true
        val address = coroutineScope {
            // The glasses report the address once their server is up, before or after the phone joined.
            val reported = async { glasses.awaitPerform(SdkGlassesActions.START_LIVE_VIDEO, "$ssid\n$password") }
            delay(ACCESS_POINT_START_MS)
            if (reported.isCompleted) reported.await().onFailure { throw refused(it.message) }
            onStep(LiveVideoStep.JOINING_WIFI)
            joinAsked = true
            network.join(ssid, password)?.let { error ->
                throw LiveVideoException(getString(Res.string.ios_heycyan_live_join_failed, ssid), error)
            }
            onStep(LiveVideoStep.OPENING_STREAM)
            reported.await().getOrElse { throw refused(it.message) }
        }
        val urls = MoyoungLiveUrl.candidates(address) ?: throw refused("unusable live address: $address")
        return LiveVideoEndpoint(urls = urls, profile = LiveVideoStreamProfile.MOYOUNG, ssid = ssid)
    }

    private suspend fun refused(reason: String?) =
        LiveVideoException(MoyoungSyncTexts.refusal(MoyoungWifiRefusal.of(reason)), "live video: $reason")

    override suspend fun close() {
        if (liveAsked) {
            liveAsked = false
            bridge()?.takeIf { isConnected() }?.awaitPerform(SdkGlassesActions.STOP_LIVE_VIDEO)
        }
        if (joinAsked) {
            joinAsked = false
            network.leave()
        }
    }

    override suspend fun awaitFailure(): LiveVideoException {
        while (isConnected()) delay(1_000L)
        return LiveVideoException(getString(Res.string.ios_heycyan_live_lost), "MoYoung glasses disconnected")
    }

    private companion object {
        /** As for a media sync: the access point needs this long before the phone can join. */
        const val ACCESS_POINT_START_MS = 5_000L
    }
}
