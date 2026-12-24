package com.fersaiyan.cyanbridge.ota

import android.content.Context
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
import com.fersaiyan.cyanbridge.network.DeviceWifi
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareBatteryRule
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareCensus
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.shared.glasses.GlassesUpdateHub
import com.fersaiyan.cyanbridge.shared.glasses.GlassesUpdateStep
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import com.fersaiyan.cyanbridge.ui.dialog.ExpressiveDialogs
import com.oudmon.ble.base.bluetooth.BleOperateManager
import com.oudmon.ble.base.bluetooth.DeviceManager
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** What the offer needs from the update code; [OtaCoordinator]. */
internal interface ChipUpdates {
    /** Live, a call, a sync, a recording, Walking Aid or another update uses the glasses. */
    fun isGlassesBusy(): Boolean

    /** Setup is done and the person sees the glasses screen, with no popup or question over it. */
    fun isScreenFree(): Boolean

    /** Runs [start] once the permissions [chip]'s update needs are there; asks for them first. */
    fun whenPermitted(chip: CyanBridgeLineChip, start: () -> Unit)

    /** See [OtaCoordinator.startChipUpdate]. */
    fun startChipUpdate(
        chip: CyanBridgeLineChip,
        target: String,
        downloadingLabel: String,
        download: suspend (DownloadProgress) -> File?,
        onFinished: (OtaState, OtaFailureStage?) -> Unit,
    ): Boolean
}

/** Shows a popup; [onDismiss] runs however it closes, before a button's own action. */
internal typealias OfferPopup = (
    title: String,
    message: String,
    confirm: ExpressiveDialogs.Action,
    dismiss: ExpressiveDialogs.Action?,
    onDismiss: () -> Unit,
) -> ExpressiveDialogs.Handle?

/** The connected HeyCyan glasses, as the offer sees them. */
internal interface OfferGlasses {
    fun isConnected(): Boolean
    fun address(): String?

    /** What each chip reports; null when the glasses do not answer. */
    suspend fun versions(): Map<CyanBridgeLineChip, FirmwareIdentity>?
    suspend fun battery(): HeyCyanFirmwareBattery.Reading?

    /** The level they last reported by themselves, while it is recent. */
    fun reportedBattery(): Int?
}

/**
 * Offers CyanBridge's own firmware to qualifying HeyCyan glasses: at most one offer per connection, after the
 * connect-time authorization succeeded, when the glasses are idle and nothing else wants the person's attention: it
 * comes after setup and after every other popup of the glasses screen ([SCREEN_FREE_MS]). The Bluetooth chip goes
 * first; the camera chip waits for a connection without that offer. "Not now" and "Remind me later" are remembered
 * per unit and installed build ([CyanBridgeLineChip.snoozeMs]).
 */
internal class CyanBridgeLineUpdate(
    private val activity: AppCompatActivity,
    private val updates: ChipUpdates,
    private val client: CyanBridgeLineSource = CyanBridgeLineClient(activity),
    private val glasses: OfferGlasses = ConnectedOfferGlasses(activity),
    /** Where [client] waits for the network. */
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val popup: OfferPopup = { title, message, confirm, dismiss, onDismiss ->
        ExpressiveDialogs.alert(activity, title, message, confirm = confirm, dismiss = dismiss, onDismiss = onDismiss)
    },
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
     * The authorization whose offer is still open: being decided, waiting for the battery, or a popup without an
     * answer. Turning the screen closes all of these, so the next screen starts over with it.
     */
    var openOffer: OfflineUnlockResult? = null
        private set

    /** An update ended on this connection; the camera chip is not offered right behind it. */
    @Volatile
    private var updatedHere = false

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
        openOffer = result
        launchOffer(token)
    }

    private fun launchOffer(token: Long) {
        deciding = true
        activity.lifecycleScope.launch {
            try {
                offer(token)
                if (offerHandle == null) openOffer = null
            } finally {
                deciding = false
            }
        }
    }

    fun onDisconnected() {
        once.reset()
        openOffer = null
        deciding = false
        updatedHere = false
        activity.runOnUiThread {
            val open = offerHandle
            offerHandle = null // Closed by the app: no answer from the user.
            open?.dismiss()
        }
    }

    private suspend fun offer(token: Long) {
        if (!awaitQuietMoment(token, inForeground = false)) return
        val versions = readVersions() ?: return
        val mac = glasses.address() ?: return
        val bluetooth = versions.getValue(CyanBridgeLineChip.BLUETOOTH)
        if (!bluetooth.isComplete()) return
        var answer: CyanBridgeLineLookup? = null
        if (!isPutOff(CyanBridgeLineChip.BLUETOOTH, mac, bluetooth)) {
            answer = check(CyanBridgeLineChip.BLUETOOTH, bluetooth)
            if (answer is CyanBridgeLineLookup.Available) {
                return present(token, mac, CyanBridgeLineChip.BLUETOOTH, bluetooth, answer.offer.targetFirmwareVersion)
            }
        }
        if (updatedHere || !CyanBridgeLinePolicy.allowsCameraOffer(answer)) return
        val camera = versions.getValue(CyanBridgeLineChip.CAMERA)
        if (!camera.isComplete() || isPutOff(CyanBridgeLineChip.CAMERA, mac, camera)) return
        val offer = (check(CyanBridgeLineChip.CAMERA, camera) as? CyanBridgeLineLookup.Available)?.offer ?: return
        present(token, mac, CyanBridgeLineChip.CAMERA, camera, offer.targetFirmwareVersion)
    }

    /** One retry: another connect-time device-info read may take the reply. */
    private suspend fun readVersions() = glasses.versions() ?: run { delay(INFO_RETRY_MS); glasses.versions() }

    private suspend fun check(chip: CyanBridgeLineChip, installed: FirmwareIdentity) =
        withContext(io) { client.check(chip, installed) }

    private fun snooze(mac: String, installed: FirmwareIdentity) =
        AppPrefs.DeviceProfile.firmwareOfferSnoozedUntil[CyanBridgeLinePolicy.snoozeKey(mac, installed.firmwareVersion)]

    private fun isPutOff(chip: CyanBridgeLineChip, mac: String, installed: FirmwareIdentity) =
        CyanBridgeLinePolicy.isSnoozed(snooze(mac, installed)[activity], System.currentTimeMillis(), chip)

    private suspend fun present(token: Long, mac: String, chip: CyanBridgeLineChip, installed: FirmwareIdentity, target: String) {
        val snooze = snooze(mac, installed)
        fun later() {
            snooze[activity] = CyanBridgeLinePolicy.snoozeUntil(System.currentTimeMillis(), chip)
        }
        do {
            // FirmwareBatteryRule: the popup only comes once the glasses could take the update (at least 50%).
            if (!awaitUpdateBattery(token, target, ::later)) return
            if (!awaitQuietMoment(token, inForeground = true)) return
        } while (glasses.reportedBattery()?.let(FirmwareBatteryRule::allows) == false)
        DiagnosticEvents.info(DiagnosticSubsystem.BLE, "firmware offer shown", mapOf("base" to installed.firmwareVersion, "target" to target))
        val camera = chip == CyanBridgeLineChip.CAMERA
        offerHandle = popup(
            activity.getString(if (camera) R.string.fw_camera_offer_title else R.string.fw_offer_title),
            activity.getString(if (camera) R.string.fw_camera_offer_body else R.string.fw_offer_body),
            ExpressiveDialogs.Action(activity.getString(if (camera) R.string.fw_camera_offer_yes else R.string.fw_offer_update)) {
                offerHandle = null
                snooze[activity] = 0L
                DiagnosticEvents.info(DiagnosticSubsystem.BLE, "firmware offer accepted", mapOf("target" to target))
                startUpdate(token, mac, chip, installed, target)
            },
            ExpressiveDialogs.Action(activity.getString(if (camera) R.string.fw_camera_offer_later else R.string.fw_offer_not_now)) {
                offerHandle = null
                later()
            },
            // Back or a tap beside the popup is "later" too.
            {
                openOffer = null
                if (camera && offerHandle != null) later()
            },
        )
    }

    /**
     * Waits, while this connection lasts, for idle glasses and, when [inForeground], for the glasses screen to stay in
     * front with nothing over it for [SCREEN_FREE_MS]. Popups that follow each other all go first that way.
     */
    private suspend fun awaitQuietMoment(token: Long, inForeground: Boolean): Boolean {
        var freeMs = 0L
        while (once.isCurrent(token) && glasses.isConnected()) {
            val quiet = !updates.isGlassesBusy() && (
                !inForeground ||
                    activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && !HeyCyanGateTrigger.isShowingPopup() &&
                    resultHandle?.isOpen != true && updates.isScreenFree()
                )
            if (quiet && (!inForeground || freeMs >= SCREEN_FREE_MS)) return true
            delay(QUIET_POLL_MS)
            freeMs = if (quiet) freeMs + QUIET_POLL_MS else 0L
        }
        return false
    }

    /**
     * Waits, while this connection lasts, until the glasses battery allows an update. The glasses screen says so
     * meanwhile, with the level they report or, asked every [BATTERY_RECHECK_MS], answer. False after "Remind me
     * later" ([later]). While it waits the offer is not "deciding", so other connect-time popups are not held back.
     */
    private suspend fun awaitUpdateBattery(token: Long, target: String, later: () -> Unit): Boolean {
        var percent = glasses.battery()?.percent
        if (percent?.let(FirmwareBatteryRule::allows) == true) return true
        DiagnosticEvents.info(
            DiagnosticSubsystem.BLE,
            "firmware offer waits for battery",
            mapOf("battery" to (percent?.toString() ?: "unknown"), "target" to target),
        )
        deciding = false
        var putOff = false
        try {
            var askedMs = 0L
            while (once.isCurrent(token) && glasses.isConnected() && !putOff) {
                if (percent?.let(FirmwareBatteryRule::allows) == true) {
                    deciding = true
                    return true
                }
                GlassesUpdateHub.waitForBattery(percent) {
                    putOff = true
                    later()
                }
                delay(QUIET_POLL_MS)
                askedMs += QUIET_POLL_MS
                percent = if (askedMs >= BATTERY_RECHECK_MS) glasses.battery()?.percent.also { askedMs = 0L } else glasses.reportedBattery()
            }
            return false
        } finally {
            GlassesUpdateHub.stopWaitingForBattery()
        }
    }

    /** Asked at the tap too: the level may have dropped since the offer appeared. Offers again once it is enough. */
    private fun startUpdate(token: Long, mac: String, chip: CyanBridgeLineChip, installed: FirmwareIdentity, target: String) {
        activity.lifecycleScope.launch {
            val reading = glasses.battery()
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
            // The popup may have waited long: the image fits only the build it was offered for.
            val now = glasses.versions()?.get(chip)
            if (now != null && now.isComplete() && now != installed) {
                if (once.isCurrent(token)) launchOffer(token)
                return@launch
            }
            if (chip == CyanBridgeLineChip.CAMERA && DeviceWifi.wifiManager(activity)?.isWifiEnabled == false) {
                Toast.makeText(activity, R.string.fw_camera_offer_wifi_off, Toast.LENGTH_LONG).show()
                if (once.isCurrent(token)) launchOffer(token)
                return@launch
            }
            updates.whenPermitted(chip) { startUpdateNow(token, mac, chip, installed, target) }
        }
    }

    private fun showBatteryDialog(percent: Int?) {
        val message = if (percent != null) {
            activity.getString(R.string.fw_offer_battery_body, percent, FirmwareBatteryRule.MIN_PERCENT)
        } else {
            activity.getString(R.string.fw_offer_battery_unknown_body, FirmwareBatteryRule.MIN_PERCENT)
        }
        activity.runOnUiThread {
            resultHandle = popup(
                activity.getString(R.string.fw_offer_battery_title), message, ExpressiveDialogs.Action(activity.getString(R.string.fw_offer_ok)), null, {},
            )
        }
    }

    private fun startUpdateNow(token: Long, mac: String, chip: CyanBridgeLineChip, installed: FirmwareIdentity, target: String) {
        val started = once.isCurrent(token) && glasses.isConnected() && updates.startChipUpdate(
            chip = chip,
            target = target,
            downloadingLabel = activity.getString(R.string.fw_offer_downloading),
            download = { progress ->
                // The same unit must still be connected when the image arrives.
                if (!glasses.address().equals(mac, ignoreCase = true)) null
                else client.download(chip, installed, File(activity.filesDir, "ota/cyanbridge-line"), progress)
            },
            onFinished = { state, stage -> showResult(token, state, stage, mac, chip, installed.firmwareVersion, target) },
        )
        Toast.makeText(
            activity,
            if (started) R.string.fw_offer_started else R.string.fw_offer_busy,
            Toast.LENGTH_LONG,
        ).show()
    }

    private fun showResult(
        token: Long, state: OtaState, stage: OtaFailureStage?, mac: String, chip: CyanBridgeLineChip, base: String, target: String,
    ) {
        if (state == OtaState.FAILED && stage == OtaFailureStage.BATTERY) {
            // Refused before anything was sent (the level dropped after the tap): not an update attempt for the census.
            showBatteryDialog(glasses.reportedBattery())
            // The battery card takes over from the failed one.
            GlassesUpdateHub.dismiss()
            if (once.isCurrent(token)) launchOffer(token)
            return
        }
        updatedHere = true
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
        // Census (opt-out respected inside AnalyticsClient): did the update finish, or where did it stop?
        outcome?.let {
            AnalyticsClient.recordFirmwareAttempt(activity, base = base, target = target, phase = FirmwareCensus.PHASE_UPDATE, outcome = it)
        }
        if (state == OtaState.COMPLETE || unconfirmed) {
            // Remember to check, on the next connect, whether it came back (and re-authorized) on the new build.
            AppPrefs.DeviceProfile.firmwareUpdateAwaitingReconnect[activity] =
                FirmwareCensus.encodeAwaiting(
                    FirmwareCensus.AwaitingReconnect(
                        mac, base, target, System.currentTimeMillis(), unconfirmed = unconfirmed, camera = chip == CyanBridgeLineChip.CAMERA,
                    ),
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
            resultHandle = popup(
                activity.getString(title), activity.getString(message), ExpressiveDialogs.Action(activity.getString(R.string.fw_offer_ok)), null, {},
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
        val mac = glasses.address() ?: return // no address yet; wait for a later connect (until expiry)
        if (!mac.equals(record.mac, ignoreCase = true)) {
            clearAwaitingReconnect() // a different unit connected
            return
        }
        val chip = if (record.camera) CyanBridgeLineChip.CAMERA else CyanBridgeLineChip.BLUETOOTH
        val installedNow = readVersions()?.get(chip)?.firmwareVersion.orEmpty()
        // The camera chip's version can come later than the connection; a later one settles it.
        if (record.camera && installedNow.isEmpty()) return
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
        if (installedNow.isNotEmpty() && GlassesUpdateHub.update.value?.step == GlassesUpdateStep.UNCONFIRMED) GlassesUpdateHub.dismiss()
        // The user was told "update sent": now say how it ended (only when the version could be read).
        if (record.unconfirmed && installedNow.isNotEmpty()) {
            if (installed) showResultDialog(R.string.fw_offer_done_title, R.string.fw_offer_done_body)
            else showResultDialog(R.string.fw_offer_failed_title, R.string.fw_offer_failed_body)
        }
    }

    private fun clearAwaitingReconnect() {
        AppPrefs.DeviceProfile.firmwareUpdateAwaitingReconnect[activity] = ""
    }

    private companion object {
        const val TAG = "CyanBridgeLine"
        const val QUIET_POLL_MS = 2_000L
        const val SCREEN_FREE_MS = 6_000L
        const val BATTERY_RECHECK_MS = 120_000L
        const val INFO_RETRY_MS = 3_000L
    }
}

/** The glasses connected through the HeyCyan SDK. */
private class ConnectedOfferGlasses(private val context: Context) : OfferGlasses {
    override fun isConnected(): Boolean = runCatching { BleOperateManager.getInstance().isConnected }.getOrDefault(false)

    override fun address(): String? =
        runCatching { DeviceManager.getInstance().deviceAddress }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            ?: AppPrefs.DeviceProfile.lastMac[context]?.trim()?.takeIf { it.isNotEmpty() }

    override suspend fun versions(): Map<CyanBridgeLineChip, FirmwareIdentity>? = GlassesDeviceInfoReader.readGlassesDeviceInfo()?.let {
        mapOf(
            CyanBridgeLineChip.BLUETOOTH to FirmwareIdentity(it.hardwareVersion.orEmpty().trim(), it.firmwareVersion.orEmpty().trim()),
            CyanBridgeLineChip.CAMERA to FirmwareIdentity(it.wifiHardwareVersion.orEmpty().trim(), it.wifiFirmwareVersion.orEmpty().trim()),
        )
    }

    override suspend fun battery(): HeyCyanFirmwareBattery.Reading? = HeyCyanFirmwareBattery.read()

    override fun reportedBattery(): Int? = HeyCyanFirmwareBattery.reported()?.percent
}
