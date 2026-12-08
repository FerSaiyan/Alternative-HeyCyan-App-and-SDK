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
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareBatteryRule
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareCensus
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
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

    @Volatile
    private var resultHandle: ExpressiveDialogs.Handle? = null

    /** This connection's offer is still being decided (device info, server check, waiting for a quiet moment). */
    @Volatile
    private var deciding = false

    /**
     * True while the update offer may still appear, is on screen, or its result popup is: other
     * connect-time popups (the controls walkthrough) wait for it.
     */
    fun isOfferActive(): Boolean =
        deciding || offerHandle?.isOpen == true || resultHandle?.isOpen == true

    fun onAuthorizationSettled(result: OfflineUnlockResult) {
        // Census: if a just-updated unit is coming back, record whether it re-authorized on the new
        // build. Runs on every connect, regardless of whether an offer is allowed this time.
        activity.lifecycleScope.launch { recordReconnectIfAwaiting(result) }
        if (!CyanBridgeLinePolicy.authorizationAllowsOffer(result)) {
            Log.i(TAG, "no offer on this connection: authorization=$result")
            return
        }
        val token = once.claim() ?: return
        launchOffer(token)
    }

    private fun launchOffer(token: Long) {
        deciding = true
        activity.lifecycleScope.launch {
            try {
                offer(token)
            } finally {
                deciding = false
            }
        }
    }

    fun onDisconnected() {
        once.reset()
        deciding = false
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
        // FirmwareBatteryRule: the offer only appears once the glasses could take the update (at least 50%).
        if (!awaitUpdateBattery(token, target)) return
        if (!awaitQuietMoment(token, inForeground = true)) return
        DiagnosticEvents.info(DiagnosticSubsystem.BLE, "firmware offer shown", mapOf("base" to installed.firmwareVersion, "target" to target))

        offerHandle = ExpressiveDialogs.alert(
            activity = activity,
            title = activity.getString(R.string.fw_offer_title),
            message = activity.getString(R.string.fw_offer_body),
            confirm = ExpressiveDialogs.Action(activity.getString(R.string.fw_offer_update)) {
                offerHandle = null
                DiagnosticEvents.info(DiagnosticSubsystem.BLE, "firmware offer accepted", mapOf("target" to target))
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

    /**
     * Waits, while this connection lasts, until the glasses battery allows an update, asking again every
     * [BATTERY_RECHECK_MS]. While it waits the offer is not "deciding",
     * so other connect-time popups are not held back.
     */
    private suspend fun awaitUpdateBattery(token: Long, target: String): Boolean {
        var waiting = false
        while (once.isCurrent(token) && isConnected()) {
            val reading = HeyCyanFirmwareBattery.read()
            if (reading?.allowsUpdate == true) {
                deciding = true
                return true
            }
            if (!waiting) {
                waiting = true
                deciding = false
                DiagnosticEvents.info(
                    DiagnosticSubsystem.BLE,
                    "firmware offer waits for battery",
                    mapOf("battery" to (reading?.percent?.toString() ?: "unknown"), "charging" to reading?.charging.toString(), "target" to target),
                )
            }
            delay(BATTERY_RECHECK_MS)
        }
        return false
    }

    /** Asked at the tap too: the level may have dropped since the offer appeared. Offers again once it is enough. */
    private fun startUpdate(token: Long, mac: String, installed: BleFirmwareIdentity, target: String) {
        activity.lifecycleScope.launch {
            val reading = HeyCyanFirmwareBattery.read()
            if (reading?.allowsUpdate != true) {
                DiagnosticEvents.info(
                    DiagnosticSubsystem.BLE,
                    "firmware update refused: battery",
                    mapOf("battery" to (reading?.percent?.toString() ?: "unknown"), "charging" to reading?.charging.toString()),
                )
                showBatteryDialog(reading?.percent)
                if (once.isCurrent(token)) launchOffer(token)
                return@launch
            }
            startUpdateNow(token, mac, installed, target)
        }
    }

    private fun showBatteryDialog(percent: Int?) {
        val message = if (percent != null) {
            activity.getString(R.string.fw_offer_battery_body, percent, FirmwareBatteryRule.MIN_PERCENT)
        } else {
            activity.getString(R.string.fw_offer_battery_unknown_body, FirmwareBatteryRule.MIN_PERCENT)
        }
        activity.runOnUiThread {
            resultHandle = ExpressiveDialogs.alert(
                activity = activity,
                title = activity.getString(R.string.fw_offer_battery_title),
                message = message,
                confirm = ExpressiveDialogs.Action(activity.getString(R.string.fw_offer_ok)),
            )
        }
    }

    private fun startUpdateNow(token: Long, mac: String, installed: BleFirmwareIdentity, target: String) {
        val started = once.isCurrent(token) && isConnected() && coordinator.startBluetoothOnlyUpdate(
            downloadingLabel = activity.getString(R.string.fw_offer_downloading),
            download = {
                // The same unit must still be connected when the image arrives.
                if (!currentMac().equals(mac, ignoreCase = true)) null
                else client.download(installed, File(activity.filesDir, "ota/cyanbridge-line"))
            },
            onFinished = { state, stage -> showResult(state, stage, mac, installed.firmwareVersion, target) },
        )
        Toast.makeText(
            activity,
            if (started) R.string.fw_offer_started else R.string.fw_offer_busy,
            Toast.LENGTH_LONG,
        ).show()
    }

    private fun showResult(state: OtaState, stage: OtaFailureStage?, mac: String, base: String, target: String) {
        if (state == OtaState.FAILED && stage == OtaFailureStage.BATTERY) {
            // Refused before anything was sent (the level dropped after the tap): not an update attempt for the census.
            showBatteryDialog(com.fersaiyan.cyanbridge.shared.glasses.GlassesConditionState.snapshot().batteryPercent)
            return
        }
        // The transfer finished but the glasses were not back in time: the image is most likely installed (field
        // case 2026-12-06). Not a failure; the next connect reads the version and tells the user.
        val unconfirmed = state == OtaState.FAILED && stage == OtaFailureStage.CONFIRM
        val outcome = when {
            state == OtaState.COMPLETE -> FirmwareCensus.OUTCOME_SUCCESS
            unconfirmed -> FirmwareCensus.OUTCOME_UNCONFIRMED
            state == OtaState.FAILED -> when (stage) {
                OtaFailureStage.DOWNLOAD -> FirmwareCensus.OUTCOME_FAILURE_DOWNLOAD
                OtaFailureStage.TRANSFER -> FirmwareCensus.OUTCOME_FAILURE_TRANSFER
                else -> FirmwareCensus.OUTCOME_FAILURE
            }
            else -> null // cancelled by the user
        }
        DiagnosticEvents.info(
            DiagnosticSubsystem.BLE,
            "firmware update result",
            mapOf("state" to state.name, "stage" to (stage?.name ?: ""), "outcome" to (outcome ?: "cancelled"), "target" to target),
        )
        // Census (opt-out respected inside AnalyticsClient): did the Bluetooth-only update finish, or where did it stop?
        outcome?.let {
            AnalyticsClient.recordFirmwareAttempt(activity, base = base, target = target, phase = FirmwareCensus.PHASE_UPDATE, outcome = it)
        }
        if (state == OtaState.COMPLETE || unconfirmed) {
            // Remember to check, on the next connect, whether it came back (and re-authorized) on the new build.
            AppPrefs.DeviceProfile.firmwareUpdateAwaitingReconnect[activity] =
                FirmwareCensus.encodeAwaiting(
                    FirmwareCensus.AwaitingReconnect(mac, base, target, System.currentTimeMillis(), unconfirmed = unconfirmed),
                )
        }
        val (title, message) = when {
            state == OtaState.COMPLETE -> R.string.fw_offer_done_title to R.string.fw_offer_done_body
            unconfirmed -> R.string.fw_offer_sent_title to R.string.fw_offer_sent_body
            state == OtaState.FAILED -> R.string.fw_offer_failed_title to R.string.fw_offer_failed_body
            else -> return // cancelled by the user
        }
        showResultDialog(title, message)
    }

    private fun showResultDialog(title: Int, message: Int) {
        activity.runOnUiThread {
            resultHandle = ExpressiveDialogs.alert(
                activity = activity,
                title = activity.getString(title),
                message = activity.getString(message),
                confirm = ExpressiveDialogs.Action(activity.getString(R.string.fw_offer_ok)),
            )
        }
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
        val installed = installedNow.equals(record.target, ignoreCase = true)
        DiagnosticEvents.info(
            DiagnosticSubsystem.BLE,
            "firmware update reconnect",
            mapOf("outcome" to outcome, "installed_target" to installed.toString(), "was_unconfirmed" to record.unconfirmed.toString()),
        )
        clearAwaitingReconnect()
        // The user was told "update sent": now say how it ended (only when the version could be read).
        if (record.unconfirmed && installedNow.isNotEmpty()) {
            if (installed) showResultDialog(R.string.fw_offer_done_title, R.string.fw_offer_done_body)
            else showResultDialog(R.string.fw_offer_failed_title, R.string.fw_offer_failed_body)
        }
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
        const val BATTERY_RECHECK_MS = 120_000L
        const val INFO_RETRY_MS = 3_000L
    }
}
