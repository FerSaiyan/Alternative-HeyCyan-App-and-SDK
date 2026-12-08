package com.fersaiyan.cyanbridge.ota

import android.util.Log
import com.fersaiyan.cyanbridge.glasses.GlassesDeviceInfoReader
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.ui.MyApplication
import com.oudmon.ble.base.bluetooth.BleOperateManager
import com.oudmon.ble.base.bluetooth.DeviceManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * BLE reconnect + fresh device-info gate that [OtaManager] runs between combined OTA stages.
 *
 * After a BLE DFU the glasses write the new image and reboot, which can take well over 30 s; the first field update
 * (A02S 5.40.14 -> 5.40.91, 2026-12-06) was reported failed although the unit came back on the new build. So the
 * post-DFU stages wait [AFTER_DFU_RECONNECT_MS], ask the SDK to reconnect again every [RECONNECT_RETRY_MS], and retry
 * the device-info read; after a Bluetooth-only update only the BLE versions are required (the Wi-Fi chip may answer
 * late and its versions did not change).
 */
internal class OtaBleReadiness {
    /** Address of the glasses the current OTA session was started against. */
    var otaExpectedDeviceAddress: String? = null

    /** Require a live BLE link and a new four-field device-info response between OTA stages. */
    suspend fun awaitFreshBleReadiness(stage: OtaReadinessStage): Boolean {
        val bleManager = BleOperateManager.getInstance()
        val reportedDeviceAddress = runCatching { DeviceManager.getInstance().deviceAddress }
            .getOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        val deviceAddress = reportedDeviceAddress ?: otaExpectedDeviceAddress
            ?: run {
                Log.e("Ota", "Cannot perform $stage readiness check without the glasses address")
                return false
            }
        otaExpectedDeviceAddress = otaExpectedDeviceAddress ?: deviceAddress
        if (reportedDeviceAddress != null &&
            !reportedDeviceAddress.equals(otaExpectedDeviceAddress, ignoreCase = true)
        ) {
            Log.e(
                "Ota",
                "Refusing $stage readiness for a different BLE device: " +
                    "expected=$otaExpectedDeviceAddress, reported=$reportedDeviceAddress",
            )
            return false
        }

        val startedAt = System.currentTimeMillis()
        fun event(step: String, extra: Map<String, String> = emptyMap()) = DiagnosticEvents.info(
            DiagnosticSubsystem.BLE,
            "ota readiness",
            mapOf("stage" to stage.name, "step" to step, "ms" to (System.currentTimeMillis() - startedAt).toString()) + extra,
        )
        if (stage.afterBleDfu) {
            // Match OTAActivity$dfuOpResult$1: invalidate the cached BLE version before
            // disconnecting, then repopulate it only from the fresh post-update read.
            val application = MyApplication.getInstance()
            application.firmwareVersion = ""
            application.hardwareVersion = ""
            delay(1_000)
            if (bleManager.isConnected) {
                try {
                    bleManager.disconnect()
                } catch (error: Exception) {
                    Log.e("Ota", "Could not disconnect for post-DFU readiness", error)
                    return false
                }
                val disconnected = withTimeoutOrNull(10_000) {
                    while (bleManager.isConnected) delay(100)
                    true
                } ?: false
                if (!disconnected) {
                    Log.e("Ota", "BLE did not disconnect for post-DFU readiness")
                    return false
                }
            }
        }

        fun requestConnect(): Boolean {
            try {
                bleManager.reConnectMac = deviceAddress
            } catch (_: Throwable) {
                // Optional SDK property; connectDirectly still uses the explicit address.
            }
            return try {
                bleManager.connectDirectly(deviceAddress)
                true
            } catch (error: Exception) {
                Log.e("Ota", "Could not reconnect for $stage readiness", error)
                false
            }
        }

        // A rebooting unit may refuse the first attempts: keep asking until it is back or the window closes.
        val reconnectWindowMs = if (stage.afterBleDfu) AFTER_DFU_RECONNECT_MS else RECONNECT_MS
        if (!bleManager.isConnected) event("reconnecting")
        val connected = withTimeoutOrNull(reconnectWindowMs) {
            var lastRequestAt = 0L
            while (!bleManager.isConnected) {
                val now = System.currentTimeMillis()
                if (now - lastRequestAt >= RECONNECT_RETRY_MS) {
                    lastRequestAt = now
                    if (!requestConnect() && !stage.afterBleDfu) return@withTimeoutOrNull false
                }
                delay(250)
            }
            true
        } ?: false
        if (!connected) {
            Log.e("Ota", "BLE did not reconnect for $stage readiness")
            event("not reconnected")
            return false
        }
        event("reconnected")

        val reconnectedDeviceAddress = runCatching { DeviceManager.getInstance().deviceAddress }
            .getOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        if (reconnectedDeviceAddress != null &&
            !reconnectedDeviceAddress.equals(otaExpectedDeviceAddress, ignoreCase = true)
        ) {
            Log.e(
                "Ota",
                "Refusing $stage readiness after reconnect for a different BLE device: " +
                    "expected=$otaExpectedDeviceAddress, reported=$reconnectedDeviceAddress",
            )
            return false
        }

        // The first read right after a reboot can time out or come back partial: retry within the post-DFU budget.
        val readAttempts = if (stage.afterBleDfu) AFTER_DFU_INFO_ATTEMPTS else 1
        val requireWifiVersions = stage != OtaReadinessStage.AFTER_BLE_ONLY
        var deviceInfo: com.oudmon.ble.base.communication.bigData.resp.DeviceInfoResponse? = null
        for (attempt in 1..readAttempts) {
            val info = GlassesDeviceInfoReader.readGlassesDeviceInfo()
            val required = info != null &&
                !info.hardwareVersion.isNullOrBlank() && !info.firmwareVersion.isNullOrBlank() &&
                (!requireWifiVersions || (!info.wifiHardwareVersion.isNullOrBlank() && !info.wifiFirmwareVersion.isNullOrBlank()))
            if (required) {
                deviceInfo = info
                break
            }
            Log.w("Ota", "Fresh syncDeviceInfo ${if (info == null) "failed" else "was incomplete"} for $stage (attempt $attempt/$readAttempts)")
            event(if (info == null) "info failed" else "info incomplete", mapOf("attempt" to attempt.toString()))
            if (attempt < readAttempts) delay(AFTER_DFU_INFO_RETRY_MS)
        }
        if (deviceInfo == null) return false
        MyApplication.getInstance().hardwareVersion = deviceInfo.hardwareVersion.orEmpty()
        MyApplication.getInstance().firmwareVersion = deviceInfo.firmwareVersion.orEmpty()
        com.fersaiyan.cyanbridge.devices.DeviceProfileStore.onHeyCyanFirmwareVersion(MyApplication.getInstance(), deviceInfo.firmwareVersion)
        Log.i(
            "Ota",
            "Fresh $stage readiness passed: ble=${deviceInfo.hardwareVersion}/${deviceInfo.firmwareVersion}, " +
                "wifi=${deviceInfo.wifiHardwareVersion}/${deviceInfo.wifiFirmwareVersion}",
        )
        event("ready", mapOf("firmware" to deviceInfo.firmwareVersion.orEmpty()))
        return true
    }

    private companion object {
        /** Between combined stages (after the Wi-Fi image), as before. */
        const val RECONNECT_MS = 30_000L

        /** After a BLE DFU: the unit writes the image and reboots first. */
        const val AFTER_DFU_RECONNECT_MS = 120_000L
        const val RECONNECT_RETRY_MS = 15_000L
        const val AFTER_DFU_INFO_ATTEMPTS = 3
        const val AFTER_DFU_INFO_RETRY_MS = 5_000L
    }
}
