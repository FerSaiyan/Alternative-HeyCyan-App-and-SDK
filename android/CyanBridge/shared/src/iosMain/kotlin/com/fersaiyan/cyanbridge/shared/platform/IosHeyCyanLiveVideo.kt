package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.glasses.offlineauth.HeyCyanAuthProtocol
import com.fersaiyan.cyanbridge.shared.ble.VendorGlassesBridge
import com.fersaiyan.cyanbridge.shared.ble.VendorWifiCredentials
import com.fersaiyan.cyanbridge.shared.ble.awaitGlassesControl
import com.fersaiyan.cyanbridge.shared.ble.awaitSerialFrame
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSession
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSessionCoordinator
import com.fersaiyan.cyanbridge.shared.glasses.HeyCyanCommands
import com.fersaiyan.cyanbridge.shared.glasses.HeyCyanControlReply
import com.fersaiyan.cyanbridge.shared.glasses.HeyCyanLiveMode
import com.fersaiyan.cyanbridge.shared.media.video.GlassesLiveVideoSource
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoEndpoint
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoException
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoNetwork
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoProblem
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoStep
import com.fersaiyan.cyanbridge.shared.media.rtsp.LiveVideoRule
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoStreamProfile
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoUser
import kotlin.native.Platform
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.getString
import platform.NetworkExtension.NEHotspotConfigurationManager

/** The Wi-Fi steps [IosHeyCyanLiveVideo] shares with the media sync. */
internal interface IosHeyCyanWifiSteps {
    /** Joins [credentials] with a time limit; null when iOS accepted, else why not. */
    suspend fun join(credentials: VendorWifiCredentials): String?

    /** Where the glasses may be, most likely first, after waiting briefly for the address they report. */
    suspend fun glassesAddresses(bridge: VendorGlassesBridge): List<String>
}

/**
 * HeyCyan / AQC live video over the glasses' own hotspot: `02 01 14 02` starts it, the phone joins the hotspot they
 * announce, a heartbeat keeps it running and `02 01 15 01` stops it. Android uses the Wi-Fi Direct form of the same
 * command (LivePreviewManager), which iOS apps cannot join. The caller holds the exclusive glasses session.
 */
internal class IosHeyCyanLiveVideo(
    private val vendor: () -> VendorGlassesBridge?,
    private val attached: StateFlow<Boolean>,
    /** The camera chip's version as last read; null when not known. */
    private val cameraVersion: () -> String?,
    private val starter: IosHeyCyanHotspotStarter,
    private val wifi: IosHeyCyanWifiSteps,
    private val wifiP2pManager: IosWifiP2pManager,
    private val onStart: () -> Unit,
) : GlassesLiveVideoSource {
    private var started = false

    /** The whole time for the acknowledgement of the start is over. */
    private var unanswered = false
    private var joining: String? = null
    private var joined = false

    @OptIn(kotlin.experimental.ExperimentalNativeApi::class)
    override fun asksVideoFor(user: LiveVideoUser): Boolean =
        LiveVideoRule.asksGlasses(user, cameraVersion(), debugBuild = Platform.isDebugBinary)

    override suspend fun open(onStep: (LiveVideoStep) -> Unit): LiveVideoEndpoint {
        val bridge = vendor() ?: throw LiveVideoException(getString(Res.string.ios_heycyan_live_connect))
        if (GlassesSessionCoordinator.isOwnedBy(GlassesSession.MEDIA_SYNC)) {
            throw LiveVideoException(getString(Res.string.ios_heycyan_in_use), "media sync is running")
        }
        // iOS only joins a hotspot for the app on the screen.
        if (IosBackgroundExecution.isInBackground) throw LiveVideoException(getString(Res.string.ios_heycyan_live_foreground))
        return coroutineScope {
            onStep(LiveVideoStep.STARTING_GLASSES)
            onStart()
            started = true
            unanswered = false
            val keepAlive = launch {
                while (true) {
                    delay(HeyCyanCommands.LIVE_HEARTBEAT_INTERVAL_MS)
                    heartbeat()
                }
            }
            try {
                var start = starter.start(bridge, HeyCyanControlReply.LIVE_START, HeyCyanCommands.LIVE_START_HOTSPOT)
                if ((start as? HotspotStart.Stopped)?.stage == IosHeyCyanHotspotStarter.STAGE_NO_ANSWER) {
                    // As on Android (HeyCyanLiveMode): stopped and started once more.
                    bridge.awaitGlassesControl(HeyCyanCommands.LIVE_STOP)
                    delay(HeyCyanLiveMode.RESTART_PAUSE_MS)
                    start = starter.start(bridge, HeyCyanControlReply.LIVE_START, HeyCyanCommands.LIVE_START_HOTSPOT)
                }
                if (start is HotspotStart.Stopped) {
                    unanswered = start.stage == IosHeyCyanHotspotStarter.STAGE_NO_ANSWER
                    // Refused: nothing runs, and the stop command would only be refused too.
                    val lowBattery = start.stage == IosHeyCyanHotspotStarter.STAGE_LOW_BATTERY
                    if (lowBattery || start.stage == IosHeyCyanHotspotStarter.STAGE_REFUSED) started = false
                    throw LiveVideoException(
                        start.message, start.stage,
                        problem = when (start.stage) {
                            IosHeyCyanHotspotStarter.STAGE_LOW_BATTERY -> LiveVideoProblem.BATTERY_LOW
                            IosHeyCyanHotspotStarter.STAGE_NO_ANSWER -> LiveVideoProblem.CAMERA_STUCK
                            else -> LiveVideoProblem.GLASSES
                        },
                    )
                }
                val hotspot = (start as HotspotStart.Ready).hotspot
                val ssid = hotspot.credentials.ssid

                onStep(LiveVideoStep.JOINING_WIFI)
                joining = ssid
                val addressBefore = wifiAddress()
                wifi.join(hotspot.credentials)?.let { error ->
                    throw LiveVideoException(getString(Res.string.ios_heycyan_live_join_failed, ssid), error)
                }
                joined = true
                wifiP2pManager.markConnected()

                onStep(LiveVideoStep.OPENING_STREAM)
                // The join is accepted before the phone has its address on the new network. The same address as before is
                // fine too: the phone may have been on this hotspot already.
                withTimeoutOrNull(ADDRESS_TIMEOUT_MS) { while (wifiAddress().let { it == null || it == addressBefore }) delay(250) }
                if (wifiAddress() == null) {
                    throw LiveVideoException(getString(Res.string.ios_heycyan_live_join_failed, ssid), "no Wi-Fi address")
                }
                val urls = HeyCyanCommands.liveUrls(wifi.glassesAddresses(bridge))
                PlatformLogger.i(TAG, "Live video ready on $ssid (${hotspot.source}): $urls")
                DiagnosticEvents.info(DiagnosticSubsystem.LIVE, "HeyCyan live hotspot joined", mapOf("ssid_source" to hotspot.source))
                LiveVideoEndpoint(
                    urls = urls,
                    profile = LiveVideoStreamProfile.HEYCYAN,
                    network = LiveVideoNetwork.GLASSES_HOTSPOT,
                    ssid = ssid,
                    heartbeatIntervalMs = HeyCyanCommands.LIVE_HEARTBEAT_INTERVAL_MS,
                )
            } finally {
                keepAlive.cancel()
            }
        }
    }

    private fun wifiAddress(): String? = IosNetworkInterfaces.wifiIpv4()?.address?.takeUnless { it.startsWith("169.254.") }

    override suspend fun close() {
        if (started) {
            started = false
            // The glasses lose a stop that comes before they acknowledged the start.
            if (attached.value && !unanswered) starter.awaitAnswer(HeyCyanLiveMode.START_REPLY_MS)
            val stopped = vendor()?.awaitGlassesControl(HeyCyanCommands.LIVE_STOP) == true
            PlatformLogger.i(TAG, "Live video stop ${if (stopped) "sent" else "not sent (glasses disconnected)"}")
            DiagnosticEvents.info(DiagnosticSubsystem.LIVE, "HeyCyan live stopped", mapOf("stop_sent" to stopped.toString()))
        }
        val ssid = joining ?: return
        joining = null
        wifiP2pManager.disconnect()
        // A join that was cancelled could still go through later; without its configuration iOS drops it. A completed one
        // stays saved, so the next start does not ask again.
        if (!joined) NEHotspotConfigurationManager.sharedManager.removeConfigurationForSSID(ssid)
        joined = false
    }

    override suspend fun heartbeat() {
        vendor()?.awaitSerialFrame(
            HeyCyanAuthProtocol.bcFrame(HeyCyanAuthProtocol.CMD_HEARTBEAT, HeyCyanCommands.heartbeat(HeyCyanCommands.LIVE_HEARTBEAT_MODE)),
        )
    }

    override suspend fun awaitFailure(): LiveVideoException {
        attached.first { !it }
        return LiveVideoException(getString(Res.string.ios_heycyan_live_lost), "Bluetooth link lost")
    }

    private companion object {
        const val TAG = "HeyCyanLiveVideo"
        const val ADDRESS_TIMEOUT_MS = 8_000L
    }
}
