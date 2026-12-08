package com.fersaiyan.cyanbridge.ota

import android.util.Log
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareBatteryRule
import com.fersaiyan.cyanbridge.shared.glasses.GlassesConditionState
import com.fersaiyan.cyanbridge.ui.main.BatteryResponseParser
import com.oudmon.ble.base.bluetooth.BleOperateManager
import com.oudmon.ble.base.communication.LargeDataHandler
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The HeyCyan glasses battery for firmware updates ([FirmwareBatteryRule]: at least 50%). HeyCyan
 * firmware does not refuse a low-battery update itself, so the app checks before offering and before sending.
 * Asks the glasses ([LargeDataHandler.syncBattery]) and records the reply in [GlassesConditionState]; without a
 * reply it uses the level the glasses last reported (device notify 0x05) when that is recent.
 */
internal object HeyCyanFirmwareBattery {
    data class Reading(val percent: Int, val charging: Boolean?) {
        val allowsUpdate: Boolean get() = FirmwareBatteryRule.allows(percent)
    }

    private const val TAG = "HeyCyanFwBattery"
    private const val CALLBACK_KEY = "firmware_update"
    private const val READ_TIMEOUT_MS = 5_000L
    private const val RECENT_MS = 5 * 60_000L

    @Volatile
    private var pending: CompletableDeferred<Unit>? = null

    /** A fresh reading, or a recent reported one; null when the level is unknown. */
    suspend fun read(): Reading? {
        if (runCatching { BleOperateManager.getInstance().isConnected }.getOrDefault(false)) {
            val reply = CompletableDeferred<Unit>()
            pending = reply
            try {
                // Re-registered each time: the SDK keeps one callback per key, and a reconnect may drop it.
                LargeDataHandler.getInstance().addBatteryCallBack(CALLBACK_KEY) { _, response ->
                    val result = BatteryResponseParser.parse(response)
                    result.battery?.let { GlassesConditionState.onBattery(it, result.charging, System.currentTimeMillis()) }
                    pending?.complete(Unit)
                }
                LargeDataHandler.getInstance().syncBattery()
                if (withTimeoutOrNull(READ_TIMEOUT_MS) { reply.await() } == null) Log.w(TAG, "No battery reply; using the last report")
            } catch (error: Exception) {
                Log.w(TAG, "Could not ask the glasses for their battery", error)
            } finally {
                pending = null
            }
        }
        val condition = GlassesConditionState.snapshot().freshAt(System.currentTimeMillis(), RECENT_MS)
        val percent = condition.batteryPercent ?: return null
        return Reading(percent, condition.charging)
    }

    /** For the OTA dashboard (English, like its other messages): why an update may not start; null when it may. */
    suspend fun refusal(): String? {
        val reading = read() ?: return "The glasses did not report their battery level. Reconnect them and try again."
        return if (reading.allowsUpdate) null else FirmwareBatteryRule.refusal(reading.percent)
    }
}
