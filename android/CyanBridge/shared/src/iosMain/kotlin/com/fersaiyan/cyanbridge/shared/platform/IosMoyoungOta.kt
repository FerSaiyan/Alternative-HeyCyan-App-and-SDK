package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.ble.SdkGlassesActions
import com.fersaiyan.cyanbridge.shared.ble.SdkGlassesBridge
import com.fersaiyan.cyanbridge.shared.ble.awaitConnect
import com.fersaiyan.cyanbridge.shared.ble.awaitPerform
import com.fersaiyan.cyanbridge.shared.devices.UnitMac
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungVersions
import com.fersaiyan.cyanbridge.shared.ota.MoyoungCameraEvent
import com.fersaiyan.cyanbridge.shared.ota.MoyoungCameraUpdate
import com.fersaiyan.cyanbridge.shared.ota.MoyoungCameraUpdatePort
import com.fersaiyan.cyanbridge.shared.ota.MoyoungFirmwareInstaller
import com.fersaiyan.cyanbridge.shared.ota.MoyoungFirmwarePort
import com.fersaiyan.cyanbridge.shared.ota.MoyoungUpdateServer
import com.fersaiyan.cyanbridge.shared.ota.RcspLink
import com.fersaiyan.cyanbridge.shared.ota.ServedFirmware
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** The MoYoung glasses of [IosOtherGlasses] as the firmware update sees them. */
internal interface IosMoyoungConnection {
    /** MoYoung's SDK while MoYoung glasses are selected. */
    val bridge: SdkGlassesBridge?
    val isConnected: Boolean
    val versions: MoyoungVersions?
    val batteryPercent: Int?

    /** Asks the glasses, and keeps the answer as [versions]. */
    suspend fun readVersions(): MoyoungVersions?

    /** What the glasses say about an update of their camera chip. */
    var onCameraFirmware: ((MoyoungCameraEvent) -> Unit)?
}

/** MoYoung's updates, which are shared with Android ([MoyoungFirmwareInstaller]), over the iPhone's MoYoung SDK. */
internal fun iosMoyoungOta(glasses: IosMoyoungConnection) = MoyoungFirmwareInstaller(
    IosMoyoungFirmwarePort(glasses),
    MoyoungUpdateServer(IosFamilyOtaHttp, IosFamilyOtaHttp, IosFamilyOtaDigests),
    IosFamilyOtaDigests,
)

private class IosMoyoungFirmwarePort(private val glasses: IosMoyoungConnection) : MoyoungFirmwarePort {
    private val link = IosRcspLink()

    override val isConnected: Boolean get() = glasses.isConnected
    override val knownVersions: MoyoungVersions? get() = glasses.versions
    override val knownBattery: Int? get() = glasses.batteryPercent

    override suspend fun readVersions(): MoyoungVersions? = glasses.readVersions()

    override suspend fun readBattery(): Int? = ask(SdkGlassesActions.BATTERY)?.toIntOrNull()?.takeIf { it in 0..100 }

    override suspend fun bluetoothAddress(): String? = ask(SdkGlassesActions.BLUETOOTH_ADDRESS)?.let(UnitMac::normalize)

    override suspend fun identifier(): String? = ask(SdkGlassesActions.GLASSES_IDENTIFIER)?.takeIf { it.isNotBlank() }

    private suspend fun ask(action: String): String? =
        glasses.bridge?.takeIf { glasses.isConnected }?.awaitPerform(action)?.getOrNull()

    override suspend fun openUpdateLink(identifier: String): RcspLink? = link.takeIf { it.open(identifier) }

    override fun closeUpdateLink() = link.close()

    override suspend fun reconnect(identifier: String) {
        glasses.bridge?.awaitConnect(identifier, "")
    }

    override suspend fun updateCamera(run: suspend (MoyoungCameraUpdatePort) -> MoyoungCameraUpdate.Result): MoyoungCameraUpdate.Result {
        val bridge = glasses.bridge ?: return MoyoungCameraUpdate.Result.Failed("The glasses are not connected.")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        try {
            return run(CameraPort(bridge, IosFirmwareHotspot(scope, "MoyoungCameraUpdate")))
        } finally {
            scope.cancel()
        }
    }

    private inner class CameraPort(private val bridge: SdkGlassesBridge, private val hotspot: IosFirmwareHotspot) : MoyoungCameraUpdatePort {
        private val wifi = moyoungWifiCredentials()

        override val isConnected: Boolean get() = glasses.isConnected
        override var onEvent: ((MoyoungCameraEvent) -> Unit)? by glasses::onCameraFirmware
        override val joinDeclined: Boolean get() = hotspot.joinDeclined

        /** The glasses' address or refusal follows as an event. */
        override suspend fun enterUpdateMode(): Boolean =
            bridge.awaitPerform(SdkGlassesActions.START_FIRMWARE_WIFI, "${wifi.first}\n${wifi.second}").isSuccess

        override suspend fun join(): String? = hotspot.join(wifi.first, wifi.second)

        override suspend fun phoneAddress(glassesHost: String?): String? = hotspot.phoneAddress(glassesHost)

        override suspend fun serve(address: String, fileName: String, image: ByteArray): () -> ServedFirmware =
            hotspot.serve(address, fileName, image)

        override suspend fun sendAddress(url: String, size: Int): Boolean =
            bridge.awaitPerform(SdkGlassesActions.SEND_CAMERA_FIRMWARE, "$url\n$size").isSuccess

        override suspend fun leaveUpdateMode() {
            bridge.awaitPerform(SdkGlassesActions.STOP_FIRMWARE_WIFI)
        }

        override suspend fun close() = hotspot.close()
    }
}
