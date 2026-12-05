package com.fersaiyan.cyanbridge.ota

import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.analytics.AnalyticsClient
import com.fersaiyan.cyanbridge.glasses.GlassesDeviceInfoReader
import com.fersaiyan.cyanbridge.glasses.offlineauth.HeyCyanGateTrigger
import com.fersaiyan.cyanbridge.glasses.offlineauth.OfflineUnlockResult
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareCensus
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import com.fersaiyan.cyanbridge.ui.dialog.ExpressiveDialogs
import com.oudmon.ble.base.bluetooth.BleOperateManager
import com.oudmon.ble.base.bluetooth.DeviceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Offers CyanBridge's Bluetooth firmware to qualifying HeyCyan glasses: once per connection, after
 * the connect-time authorization succeeded, when the app is in front and the glasses are idle.
 * "Not now" is remembered for three days per unit and installed build.
 */
internal class CyanBridgeLineUpdate(
    private val activity: AppCompatActivity,
    private val coordinator: OtaCoordinator,
    private val client: CyanBridgeLineClient = CyanBridgeLineClient(activity),
) {
    private val once = OncePerConnection()

    @Volatile
    private var offerHandle: ExpressiveDialogs.Handle? = null

    fun onAuthorizationSettled(result: OfflineUnlockResult) {
        // Census: if a just-updated unit is coming back, record whether it re-authorized on the new
        // build. Runs on every connect, regardless of whether an offer is allowed this time.
        activity.lifecycleScope.launch { recordReconnectIfAwaiting(result) }
        if (!CyanBridgeLinePolicy.authorizationAllowsOffer(result)) {
            Log.i(TAG, "no offer on this connection: authorization=$result")
            return
        }
        val token = once.claim() ?: return
        activity.lifecycleScope.launch { offer(token) }
    }

    fun onDisconnected() {
        once.reset()
        activity.runOnUiThread {
            offerHandle?.dismiss()
            offerHandle = null
        }
    }

    private suspend fun offer(token: Long) {
        if (!awaitQuietMoment(token, inForeground = false)) return
        // One retry: another connect-time device-info read may take the reply.
        val info = GlassesDeviceInfoReader.readGlassesDeviceInfo()
            ?: run { delay(INFO_RETRY_MS); GlassesDeviceInfoReader.readGlassesDeviceInfo() }
            ?: return
        val installed = BleFirmwareIdentity(
            hardwareVersion = info.hardwareVersion.orEmpty().trim(),
            firmwareVersion = info.firmwareVersion.orEmpty().trim(),
        )
        val mac = currentMac() ?: return
        if (!installed.isComplete()) return
        val snooze = AppPrefs.DeviceProfile.firmwareOfferSnoozedUntil[
            CyanBridgeLinePolicy.snoozeKey(mac, installed.firmwareVersion),
        ]
        if (CyanBridgeLinePolicy.isSnoozed(snooze[activity], System.currentTimeMillis())) return

        val lookup = withContext(Dispatchers.IO) { client.check(installed) }
        if (lookup !is CyanBridgeLineLookup.Available) return
        val target = lookup.offer.targetFirmwareVersion
        if (!awaitQuietMoment(token, inForeground = true)) return

        offerHandle = ExpressiveDialogs.alert(
            activity = activity,
            title = activity.getString(R.string.fw_offer_title),
            message = activity.getString(R.string.fw_offer_body),
            confirm = ExpressiveDialogs.Action(activity.getString(R.string.fw_offer_update)) {
                offerHandle = null
                startUpdate(token, mac, installed, target)
            },
            dismiss = ExpressiveDialogs.Action(activity.getString(R.string.fw_offer_not_now)) {
                offerHandle = null
                snooze[activity] = CyanBridgeLinePolicy.snoozeUntil(System.currentTimeMillis())
            },
        )
    }

    /**
     * Waits, while this connection lasts, for idle glasses and, when [inForeground], for the app to be
     * in front with no connection popup showing.
     */
    private suspend fun awaitQuietMoment(token: Long, inForeground: Boolean): Boolean {
        while (once.isCurrent(token) && isConnected()) {
            val quiet = !coordinator.isGlassesBusy() && (
                !inForeground ||
                    activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && !HeyCyanGateTrigger.isShowingPopup()
                )
            if (quiet) return true
            delay(QUIET_POLL_MS)
        }
        return false
    }

    private fun startUpdate(token: Long, mac: String, installed: BleFirmwareIdentity, target: String) {
        val started = once.isCurrent(token) && isConnected() && coordinator.startBluetoothOnlyUpdate(
            downloadingLabel = activity.getString(R.string.fw_offer_downloading),
            download = {
                // The same unit must still be connected when the image arrives.
                if (!currentMac().equals(mac, ignoreCase = true)) null
                else client.download(installed, File(activity.filesDir, "ota/cyanbridge-line"))
            },
            onFinished = { state -> showResult(state, mac, installed.firmwareVersion, target) },
        )
        Toast.makeText(
            activity,
            if (started) R.string.fw_offer_started else R.string.fw_offer_busy,
            Toast.LENGTH_LONG,
        ).show()
    }

    private fun showResult(state: OtaState, mac: String, base: String, target: String) {
        // Census (opt-out respected inside AnalyticsClient): did the Bluetooth-only update finish?
        when (state) {
            OtaState.COMPLETE -> {
                AnalyticsClient.recordFirmwareAttempt(
                    activity, base = base, target = target,
                    phase = FirmwareCensus.PHASE_UPDATE, outcome = FirmwareCensus.OUTCOME_SUCCESS,
                )
                // Remember to check, on the next connect, whether it re-authorizes on the new build.
                AppPrefs.DeviceProfile.firmwareUpdateAwaitingReconnect[activity] =
                    FirmwareCensus.encodeAwaiting(
                        FirmwareCensus.AwaitingReconnect(mac, base, target, System.currentTimeMillis()),
                    )
            }
            OtaState.FAILED -> AnalyticsClient.recordFirmwareAttempt(
                activity, base = base, target = target,
                phase = FirmwareCensus.PHASE_UPDATE, outcome = FirmwareCensus.OUTCOME_FAILURE,
            )
            else -> Unit // cancelled by the user
        }
        val (title, message) = when (state) {
            OtaState.COMPLETE -> R.string.fw_offer_done_title to R.string.fw_offer_done_body
            OtaState.FAILED -> R.string.fw_offer_failed_title to R.string.fw_offer_failed_body
            else -> return // cancelled by the user
        }
        ExpressiveDialogs.alert(
            activity = activity,
            title = activity.getString(title),
            message = activity.getString(message),
            confirm = ExpressiveDialogs.Action(activity.getString(R.string.fw_offer_ok)),
        )
    }

    /**
     * Second census phase. When a unit that just completed an update reconnects, record whether it
     * came back and re-authorized on the new build. The record is dropped (without recording) once it
     * expires or a different unit connects; it is recorded and cleared once the expected unit returns.
     */
    private suspend fun recordReconnectIfAwaiting(result: OfflineUnlockResult) {
        val record = FirmwareCensus.decodeAwaiting(
            AppPrefs.DeviceProfile.firmwareUpdateAwaitingReconnect[activity].orEmpty(),
        ) ?: return
        if (!FirmwareCensus.isWithinWindow(record.startedAtMs, System.currentTimeMillis())) {
            clearAwaitingReconnect()
            return
        }
        val mac = currentMac() ?: return // no address yet; wait for a later connect (until expiry)
        if (!mac.equals(record.mac, ignoreCase = true)) {
            clearAwaitingReconnect() // a different unit connected
            return
        }
        val info = GlassesDeviceInfoReader.readGlassesDeviceInfo()
            ?: run { delay(INFO_RETRY_MS); GlassesDeviceInfoReader.readGlassesDeviceInfo() }
        val installedNow = info?.firmwareVersion.orEmpty().trim()
        val ready = CyanBridgeLinePolicy.authorizationAllowsOffer(result)
        val outcome = FirmwareCensus.resolveReconnectOutcome(ready, installedNow, record.target)
        AnalyticsClient.recordFirmwareAttempt(
            activity, base = record.base, target = record.target,
            phase = FirmwareCensus.PHASE_RECONNECT, outcome = outcome,
        )
        clearAwaitingReconnect()
    }

    private fun clearAwaitingReconnect() {
        AppPrefs.DeviceProfile.firmwareUpdateAwaitingReconnect[activity] = ""
    }

    private fun isConnected(): Boolean = runCatching { BleOperateManager.getInstance().isConnected }.getOrDefault(false)

    private fun currentMac(): String? =
        runCatching { DeviceManager.getInstance().deviceAddress }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            ?: AppPrefs.DeviceProfile.lastMac[activity]?.trim()?.takeIf { it.isNotEmpty() }

    private companion object {
        const val TAG = "CyanBridgeLine"
        const val QUIET_POLL_MS = 2_000L
        const val INFO_RETRY_MS = 3_000L
    }
}
