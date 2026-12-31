package com.fersaiyan.cyanbridge.ota.family

import android.content.Context
import com.fersaiyan.cyanbridge.devices.moyoung.MoyoungW620Manager
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungVersions
import com.fersaiyan.cyanbridge.shared.ota.AndroidFirmwareDigests
import com.fersaiyan.cyanbridge.shared.ota.AndroidFirmwareHttp
import com.fersaiyan.cyanbridge.shared.ota.MoyoungCameraUpdate
import com.fersaiyan.cyanbridge.shared.ota.MoyoungCameraUpdatePort
import com.fersaiyan.cyanbridge.shared.ota.MoyoungFirmwareInstaller
import com.fersaiyan.cyanbridge.shared.ota.MoyoungFirmwarePort
import com.fersaiyan.cyanbridge.shared.ota.MoyoungUpdateServer
import com.fersaiyan.cyanbridge.shared.ota.RcspLink
import com.fersaiyan.cyanbridge.ui.hasWifiP2pPermission

/** MoYoung's updates, which are shared with the iPhone ([MoyoungFirmwareInstaller]), over Android's MoYoung SDK. */
internal fun moyoungFirmwareInstaller(context: Context, manager: () -> MoyoungW620Manager): FamilyFirmwareInstaller = SharedFirmwareInstaller(
    MoyoungFirmwareInstaller(
        AndroidMoyoungFirmwarePort(context, manager),
        MoyoungUpdateServer(AndroidFirmwareHttp, AndroidFirmwareHttp, AndroidFirmwareDigests),
        AndroidFirmwareDigests,
    ),
)

private class AndroidMoyoungFirmwarePort(private val context: Context, private val manager: () -> MoyoungW620Manager) : MoyoungFirmwarePort {
    private var link: JieliRcspGattLink? = null

    override val isConnected: Boolean get() = manager().isConnected()

    override val knownVersions: MoyoungVersions?
        get() = manager().state.value.let { state ->
            state.versions?.let(MoyoungVersions::parse) ?: state.deviceAddress?.let { MoyoungW620Manager.knownVersions(context, it) }
        }

    override val knownBattery: Int? get() = manager().state.value.batteryPercent

    override suspend fun readVersions(): MoyoungVersions? = manager().readVersions()?.let(MoyoungVersions::parse)

    override suspend fun readBattery(): Int? = manager().readBattery()

    override suspend fun bluetoothAddress(): String? = manager().state.value.deviceAddress

    override suspend fun identifier(): String? = bluetoothAddress()

    override suspend fun openUpdateLink(identifier: String): RcspLink? =
        JieliRcspGattLink(context, identifier).also { link = it }.takeIf { it.open() }

    override fun closeUpdateLink() {
        link?.close()
        link = null
    }

    override suspend fun updateCamera(run: suspend (MoyoungCameraUpdatePort) -> MoyoungCameraUpdate.Result): MoyoungCameraUpdate.Result {
        if (!hasWifiP2pPermission(context)) {
            return MoyoungCameraUpdate.Result.Failed(
                "The camera chip needs Wi-Fi: allow CyanBridge to find nearby devices in Android's settings, then try again.",
            )
        }
        return manager().updateCameraFirmware(run)
    }

    override suspend fun reconnect(identifier: String) = manager().run { connect(identifier, state.value.deviceName) }
}
