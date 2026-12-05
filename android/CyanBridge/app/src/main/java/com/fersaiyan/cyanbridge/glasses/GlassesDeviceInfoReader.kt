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
                        response?.let { GlassesWifiChipInfo.record(it.wifiHardwareVersion, it.wifiFirmwareVersion) }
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
