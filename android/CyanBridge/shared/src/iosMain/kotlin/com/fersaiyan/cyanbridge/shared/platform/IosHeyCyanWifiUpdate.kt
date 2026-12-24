package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.ble.VendorGlassesBridge
import com.fersaiyan.cyanbridge.shared.ble.awaitFirmwareLink
import com.fersaiyan.cyanbridge.shared.ble.awaitGlassesControl
import com.fersaiyan.cyanbridge.shared.devices.firmware.FamilyGlassesFirmware
import com.fersaiyan.cyanbridge.shared.glasses.AqcHotspotProtocol
import com.fersaiyan.cyanbridge.shared.glasses.FamilyOtaEvent
import com.fersaiyan.cyanbridge.shared.glasses.HeyCyanControlReply
import com.fersaiyan.cyanbridge.shared.live.video.IosIncomingServer
import com.fersaiyan.cyanbridge.shared.network.GlassesWifiNotify
import com.fersaiyan.cyanbridge.shared.ota.HeyCyanUpdateMode
import com.fersaiyan.cyanbridge.shared.ota.HeyCyanWifiUpdate
import com.fersaiyan.cyanbridge.shared.ota.HeyCyanWifiUpdatePort
import com.fersaiyan.cyanbridge.shared.ota.ServedFirmware
import com.fersaiyan.cyanbridge.shared.ota.SingleFileServer
import com.fersaiyan.cyanbridge.shared.ota.WifiFirmwarePart
import com.fersaiyan.cyanbridge.shared.ota.WifiPartInstaller
import com.fersaiyan.cyanbridge.shared.ota.WifiPartOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Every whole serial frame of the HeyCyan glasses, for work beside IosHeyCyanGlasses. */
internal object HeyCyanFrames {
    private val _all = MutableSharedFlow<HeyCyanSerialFrame>(extraBufferCapacity = 64)
    val all: SharedFlow<HeyCyanSerialFrame> = _all

    fun publish(frame: HeyCyanSerialFrame) {
        _all.tryEmit(frame)
    }
}

/**
 * The HeyCyan Wi-Fi chip's `.swu` from the iPhone ([HeyCyanWifiUpdate]) over the glasses' own hotspot, as another
 * app of the same vendor does it. It was not run on real glasses yet; without the exact "ready" answer and a hotspot name
 * nothing is sent.
 */
internal class IosHeyCyanWifiPart(
    private val vendor: () -> VendorGlassesBridge?,
    /** The camera chip's version is about to change. */
    private val onVersionChanges: () -> Unit,
) : WifiPartInstaller {
    override suspend fun install(
        part: WifiFirmwarePart,
        glasses: FamilyGlassesFirmware,
        cancelRequested: () -> Boolean,
        onEvent: (FamilyOtaEvent) -> Unit,
    ): WifiPartOutcome {
        val bridge = vendor() ?: return WifiPartOutcome.Failed("The glasses are not connected.")
        onVersionChanges()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val fiveGhz = HeyCyanHotspotPlan.isFiveGhzHotspotFirmware(glasses.modelCode, glasses.firmwareVersion)
        val command = if (fiveGhz) AqcHotspotProtocol.UPDATE_MODE_HOTSPOT_24GHZ else AqcHotspotProtocol.UPDATE_MODE_HOTSPOT
        try {
            return HeyCyanWifiUpdate(Port(bridge, scope, command)).install(part.fileName, part.image, cancelRequested) { step, percent, cancelable ->
                onEvent(
                    FamilyOtaEvent.Installing(
                        percent, cancelable,
                        when (step) {
                            HeyCyanWifiUpdate.Step.ENTERING -> "Wi-Fi part: getting the glasses ready… When the iPhone asks to join their Wi-Fi, tap Join."
                            HeyCyanWifiUpdate.Step.JOINING -> "Wi-Fi part: connecting to the glasses' Wi-Fi… Tap Join if the iPhone asks."
                            HeyCyanWifiUpdate.Step.SENDING -> "Wi-Fi part: the glasses are fetching the firmware. Keep CyanBridge open."
                            HeyCyanWifiUpdate.Step.WRITING -> "Wi-Fi part: the glasses are writing the firmware. Keep them on and near the iPhone."
                        },
                    ),
                )
            }
        } finally {
            scope.cancel()
        }
    }

    private inner class Port(
        private val bridge: VendorGlassesBridge,
        private val scope: CoroutineScope,
        private val enterCommand: ByteArray,
    ) : HeyCyanWifiUpdatePort {
        private val network = IosGlassesNetwork()
        private var server: SingleFileServer? = null
        private var joinAsked = false
        private var listening: Job? = null

        override val isConnected: Boolean get() = vendor() === bridge

        override var onNotify: ((GlassesWifiNotify) -> Unit)? = null
            set(value) {
                field = value
                listening?.cancel()
                listening = value?.let { receive ->
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        HeyCyanFrames.all.collect { frame ->
                            if (frame.opcode == HeyCyanSerialFrame.OPCODE_DEVICE_NOTIFY) GlassesWifiNotify.parse(frame.bytes)?.let(receive)
                        }
                    }
                }
            }

        override suspend fun enterUpdateMode(): HeyCyanUpdateMode = coroutineScope {
            val ready = async(start = CoroutineStart.UNDISPATCHED) {
                HeyCyanFrames.all.mapNotNull { HeyCyanControlReply.parse(it.opcode, it.payload) }
                    .first { it.dataType == HeyCyanControlReply.WORK_MODE && it.workType == HeyCyanControlReply.UPDATE }
            }
            val named = async(start = CoroutineStart.UNDISPATCHED) {
                HeyCyanFrames.all.mapNotNull { HeyCyanControlReply.updateHotspot(it.opcode, it.payload) }.first()
            }
            try {
                if (!bridge.awaitGlassesControl(enterCommand)) return@coroutineScope HeyCyanUpdateMode.NotReady("the command was not sent")
                val reply = withTimeoutOrNull(REPLY_TIMEOUT_MS) { ready.await() } ?: return@coroutineScope HeyCyanUpdateMode.NotReady("no answer")
                if (reply.errorCode != 1) return@coroutineScope HeyCyanUpdateMode.NotReady("refused, code ${reply.errorCode}")
                val hotspot = withTimeoutOrNull(HOTSPOT_TIMEOUT_MS) { named.await() }
                    ?: return@coroutineScope HeyCyanUpdateMode.NotReady("no hotspot name")
                HeyCyanUpdateMode.Ready(hotspot)
            } finally {
                ready.cancel()
                named.cancel()
            }
        }

        override suspend fun join(hotspot: AqcHotspotProtocol.HotspotCredentials): String? {
            joinAsked = true
            return network.join(hotspot.ssid, hotspot.password)
        }

        override val joinDeclined: Boolean get() = network.joinDeclined

        override suspend fun leaveNetwork() {
            if (joinAsked) runCatching { network.leave() }
            joinAsked = false
        }

        override suspend fun phoneAddress(glassesIp: String): String? = withTimeoutOrNull(ADDRESS_TIMEOUT_MS) {
            while (true) {
                val address = IosNetworkInterfaces.wifiIpv4()?.address?.takeUnless { it.startsWith("169.254.") }
                // iOS may still report the network it is leaving.
                if (address != null && network.isOnNetworkOf(glassesIp)) {
                    delay(ADDRESS_SETTLE_MS)
                    if (IosNetworkInterfaces.wifiIpv4()?.address == address) return@withTimeoutOrNull address
                }
                delay(ADDRESS_POLL_MS)
            }
            @Suppress("UNREACHABLE_CODE")
            null
        }

        override suspend fun serve(address: String, fileName: String, image: ByteArray): () -> ServedFirmware {
            val listener = IosIncomingServer(address, HTTP_PORT)
            val files = SingleFileServer(listener, "http://$address:${listener.port}/$fileName", image, scope) { PlatformLogger.i(TAG, it) }
            server = files
            files.start()
            return { files.state }
        }

        override suspend fun sendLink(url: String): Boolean = bridge.awaitFirmwareLink(url)

        override suspend fun leaveUpdateMode() {
            bridge.awaitGlassesControl(AqcHotspotProtocol.EXIT_TRANSFER_MODE)
        }

        override suspend fun close() {
            server?.close()
            server = null
            leaveNetwork()
        }
    }

    private companion object {
        const val TAG = "HeyCyanWifiUpdate"
        const val HTTP_PORT = 8080

        /** The answer comes only once the hotspot is up; the vendor waits 15 s. */
        const val REPLY_TIMEOUT_MS = 25_000L
        const val HOTSPOT_TIMEOUT_MS = 20_000L
        const val ADDRESS_TIMEOUT_MS = 15_000L
        const val ADDRESS_SETTLE_MS = 1_000L
        const val ADDRESS_POLL_MS = 250L
    }
}
