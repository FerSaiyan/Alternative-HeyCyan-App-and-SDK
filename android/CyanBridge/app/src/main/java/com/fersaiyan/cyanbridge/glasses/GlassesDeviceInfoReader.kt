package com.fersaiyan.cyanbridge.glasses

import android.util.Log
import com.oudmon.ble.base.bluetooth.BleOperateManager
import com.oudmon.ble.base.communication.LargeDataHandler
import com.oudmon.ble.base.communication.bigData.resp.DeviceInfoResponse
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/** One-shot HeyCyan BLE device-info reads (syncDeviceInfo). */
internal object GlassesDeviceInfoReader {

    /**
     * The BLE hardware and firmware strings from the last device-info reply of this connection, so other
     * connect-time readers need not ask again. Cleared on disconnect ([clearCached]).
     */
    @Volatile
    var lastBleVersions: Pair<String, String>? = null
        private set

    fun clearCached() {
        lastBleVersions = null
    }

    /**
     * Read the full [DeviceInfoResponse] from the glasses via BLE syncDeviceInfo.
     * Returns null if BLE is not connected or the request times out.
     *
     * The response contains both BLE identifiers (hardwareVersion, firmwareVersion)
     * and Wi-Fi identifiers (wifiHardwareVersion, wifiFirmwareVersion).
     */
    suspend fun readGlassesDeviceInfo(): DeviceInfoResponse? {
        if (!BleOperateManager.getInstance().isConnected) return null
        return withTimeoutOrNull(5_000) {
            suspendCancellableCoroutine { cont ->
                try {
                    LargeDataHandler.getInstance().syncDeviceInfo { _, response ->
                        response?.let {
                            GlassesWifiChipInfo.record(it.wifiHardwareVersion, it.wifiFirmwareVersion)
                            val hw = it.hardwareVersion?.trim().orEmpty()
                            val fw = it.firmwareVersion?.trim().orEmpty()
                            if (hw.isNotEmpty() && fw.isNotEmpty()) lastBleVersions = hw to fw
                        }
                        if (cont.isActive) {
                            cont.resume(response) {}
                        }
                    }
                } catch (error: Exception) {
                    Log.w("DebugOta", "syncDeviceInfo failed while preparing OTA", error)
                    if (cont.isActive) cont.resume(null) {}
                }
            }
        }
    }

    /**
     * The glasses' classic Bluetooth address as the vendor SDK reports it (`AA:BB:CC:DD:EE:FF`), or null when BLE
     * is not connected or the glasses do not answer in time.
     */
    suspend fun readClassicBluetoothAddress(): String? {
        if (!BleOperateManager.getInstance().isConnected) return null
        return withTimeoutOrNull(5_000) {
            suspendCancellableCoroutine { cont ->
                try {
                    LargeDataHandler.getInstance().syncClassicBluetooth { _, response ->
                        if (cont.isActive) cont.resume(response?.btAddress) {}
                    }
                } catch (error: Exception) {
                    Log.w("Customization", "syncClassicBluetooth failed", error)
                    if (cont.isActive) cont.resume(null) {}
                }
            }
        }
    }
}
