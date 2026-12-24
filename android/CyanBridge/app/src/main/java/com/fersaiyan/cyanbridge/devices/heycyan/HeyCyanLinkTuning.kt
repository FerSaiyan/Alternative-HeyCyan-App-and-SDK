package com.fersaiyan.cyanbridge.devices.heycyan

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.content.Context
import android.util.Log
import com.fersaiyan.cyanbridge.BuildConfig
import com.oudmon.ble.base.bluetooth.BleBaseControl
import kotlinx.coroutines.delay

/**
 * Speeds up the HeyCyan BLE link before an AI photo: high connection priority, LE 2M PHY and a
 * large ATT MTU, none of which the vendor SDK requests itself. The photo arrives in many
 * notifications, so a short connection interval and big packets keep it fast when the Bluetooth
 * headset (SCO) microphone shares the radio.
 */
object HeyCyanLinkTuning {
    private const val TAG = "HeyCyanLink"
    private const val MTU = 517

    /** Connection that already got its one-time MTU and PHY requests. */
    @Volatile private var tunedGatt: Int? = null

    /** Same as [beforePhoto] with the SDK's already-initialised Bluetooth control (no Context at hand). */
    suspend fun beforePhoto() = tune(runCatching { BleBaseControl.getInstance() }.getOrNull())

    suspend fun beforePhoto(context: Context) = tune(BleBaseControl.getInstance(context))

    @SuppressLint("MissingPermission")
    private suspend fun tune(control: BleBaseControl?) {
        if (stockLinkOverride()) {
            Log.i(TAG, "Debug override: stock link, no priority/PHY/MTU requests")
            return
        }
        if (control == null) return
        val address = control.getmDeviceAddress()
        val gatt = address?.let { runCatching { control.getGatt(it) }.getOrNull() }
        if (gatt == null) {
            Log.w(TAG, "No HeyCyan GATT connection to tune (address=$address)")
            return
        }
        try {
            val priority = gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
            val id = System.identityHashCode(gatt)
            if (tunedGatt != id) {
                gatt.setPreferredPhy(BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_LE_2M_MASK, BluetoothDevice.PHY_OPTION_NO_PREFERRED)
                val mtu = gatt.requestMtu(MTU)
                tunedGatt = id
                Log.i(TAG, "HeyCyan link: priority HIGH requested=$priority, 2M PHY requested, MTU $MTU requested=$mtu")
                // Lets the MTU exchange finish before the photo commands use the link.
                delay(400)
            } else {
                Log.i(TAG, "HeyCyan link: priority HIGH requested=$priority (MTU/PHY already requested on this connection)")
            }
        } catch (denied: SecurityException) {
            Log.w(TAG, "HeyCyan link tuning needs Bluetooth permission", denied)
        }
    }

    /**
     * Debug builds only, for A/B timing tests: `adb shell setprop debug.cyanbridge.heycyan_link stock`
     * skips the requests; any other value tunes the link. Read per photo, so it switches live.
     */
    private fun stockLinkOverride(): Boolean = debugProp("heycyan_link") == "stock"

    /**
     * HeyCyan AI-photo A/B switches, debug builds only (release builds always use the defaults):
     * `debug.cyanbridge.heycyan_order` = `parallel` opens the question microphone while the photo
     * downloads (the old order); default photo first. `debug.cyanbridge.heycyan_fetch` = `classic`
     * restarts from packet 0 with a flat 10 s timeout; default resume. `debug.cyanbridge.heycyan_ahead`
     * = 1..8 packets requested ahead; default 1.
     */
    fun photoFirst(): Boolean = debugProp("heycyan_order") != "parallel"
    fun resumeFetch(): Boolean = debugProp("heycyan_fetch") != "classic"
    /**
     * Questions record from the glasses' own Opus stream once the photo is in (photo first only);
     * `debug.cyanbridge.heycyan_mic` = `sco` uses the headset (SCO) microphone instead.
     */
    fun bleMicrophone(): Boolean = debugProp("heycyan_mic") != "sco" && photoFirst()
    /**
     * A question from the glasses' button goes on with the microphone the button opened, so their sound plays once;
     * `debug.cyanbridge.heycyan_keep_mic` = `0` closes it and opens it again after the cue.
     */
    fun keepsButtonMicrophone(): Boolean = debugProp("heycyan_keep_mic") != "0" && bleMicrophone()
    /** [com.fersaiyan.cyanbridge.shared.glasses.HeyCyanQuestionTiming.LOOK_CUE_DELAY_MS]; `debug.cyanbridge.look_cue_ms` = 0..4000 overrides it. */
    fun lookCueDelayMs(): Long = debugProp("look_cue_ms").toLongOrNull()?.coerceIn(0L, 4_000L)
        ?: com.fersaiyan.cyanbridge.shared.glasses.HeyCyanQuestionTiming.LOOK_CUE_DELAY_MS
    /**
     * When the question mic is the headset (SCO): start bringing SCO up this many ms before the
     * photo's predicted end. Default 0 (SCO waits for the whole photo, the safer order);
     * `debug.cyanbridge.sco_lead_ms` = 1..3000 tries the predictive start.
     */
    fun scoLeadMs(): Long = debugProp("sco_lead_ms").toLongOrNull()?.coerceIn(0L, 3_000L) ?: 0L
    fun packetsAhead(): Int = debugProp("heycyan_ahead").toIntOrNull()?.coerceIn(1, 8) ?: 1

    private fun debugProp(name: String): String {
        if (!BuildConfig.DEBUG) return ""
        return runCatching {
            Runtime.getRuntime().exec(arrayOf("getprop", "debug.cyanbridge.$name"))
                .inputStream.bufferedReader().use { it.readText() }.trim()
        }.getOrDefault("")
    }
}
