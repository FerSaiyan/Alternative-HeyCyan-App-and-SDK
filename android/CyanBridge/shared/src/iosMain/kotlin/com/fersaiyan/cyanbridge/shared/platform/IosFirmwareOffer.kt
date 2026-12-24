package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.glasses.offlineauth.OfflineUnlockResult
import com.fersaiyan.cyanbridge.ota.CyanBridgeLinePolicy
import com.fersaiyan.cyanbridge.ota.OncePerConnection
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareBatteryRule
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.glasses.FamilyOtaStage
import com.fersaiyan.cyanbridge.shared.glasses.FamilyOtaUiState
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSessionCoordinator
import com.fersaiyan.cyanbridge.shared.glasses.GlassesUpdateHub
import com.fersaiyan.cyanbridge.shared.ota.FirmwareUpdater
import com.fersaiyan.cyanbridge.shared.ota.FoundFirmware
import com.fersaiyan.cyanbridge.shared.ota.IosFirmwareUpdates
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppDialogAction
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppDialogs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString

/**
 * Offers CyanBridge's own Bluetooth firmware to HeyCyan glasses (Android: CyanBridgeLineUpdate): once per connection,
 * after they are activated, with enough battery and nothing else going on. The popup names the risk and nothing is sent
 * before the user accepted it. "Not now" lasts three days for these glasses and this firmware. Main thread only.
 */
internal class IosFirmwareOffer(
    private val scope: CoroutineScope,
    private val heyCyan: IosHeyCyanOta,
    private val updater: FirmwareUpdater,
    private val identifier: () -> String?,
    /** No question, recording or transfer is running, and the app is in front. */
    private val isQuiet: () -> Boolean,
) {
    private val once = OncePerConnection()
    private var job: Job? = null
    private var closeResult: (() -> Unit)? = null

    /** The offer may still appear, is on screen, or its update runs: other popups wait. */
    val isActive: Boolean get() = job?.isActive == true && !waitingForBattery || updater.isActive
    private var waitingForBattery = false

    fun onActivationSettled(result: OfflineUnlockResult) {
        if (!IosFirmwareUpdates.canInstallOffer(heyCyan.family) || !CyanBridgeLinePolicy.authorizationAllowsOffer(result)) return
        val token = once.claim() ?: return
        job = scope.launch {
            try {
                offer(token)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // No network or no answer from the server: the next connection asks again.
                PlatformLogger.i(TAG, "No firmware offer: ${error.message}")
            } finally {
                waitingForBattery = false
            }
        }
    }

    /** An open offer is for glasses that are gone; an update that runs goes on (they restart during it). */
    fun onDisconnected() {
        once.reset()
        job?.cancel()
        job = null
    }

    private suspend fun offer(token: Long) {
        if (updater.isActive) return
        val id = identifier() ?: return
        val glasses = heyCyan.readGlasses() ?: return
        val installed = glasses.firmwareVersion ?: return
        val snooze = AppPrefs.DeviceProfile.firmwareOfferSnoozedUntil[CyanBridgeLinePolicy.snoozeKey(id, installed)]
        if (CyanBridgeLinePolicy.isSnoozed(snooze.get(), platformCurrentTimeMillis())) return
        val update = heyCyan.findUpdate(glasses) ?: return
        val later = { snooze.set(CyanBridgeLinePolicy.snoozeUntil(platformCurrentTimeMillis())) }
        if (!awaitBattery(later)) return
        while (!isQuiet() || AppDialogs.isShowing || GlassesSessionCoordinator.currentSession() != null) delay(QUIET_POLL_MS)
        if (!once.isCurrent(token)) return
        val fields = mapOf("base" to installed, "target" to update.version)
        DiagnosticEvents.info(DiagnosticSubsystem.BLE, "firmware offer shown", fields)
        val accepted = AppDialogs.confirm(
            title = getString(Res.string.fw_offer_title),
            message = getString(Res.string.fw_offer_body) + " " + getString(Res.string.ios_fw_offer_keep_open),
            confirmLabel = getString(Res.string.ios_fw_offer_accept),
            cancelLabel = getString(Res.string.fw_offer_not_now),
        )
        if (!once.isCurrent(token)) return
        if (!accepted) return later()
        DiagnosticEvents.info(DiagnosticSubsystem.BLE, "firmware offer accepted", fields)
        install(update)
    }

    /**
     * Waits for the battery an update needs; the glasses screen shows the level meanwhile. False after "Remind me
     * later" ([later]).
     */
    private suspend fun awaitBattery(later: () -> Unit): Boolean {
        var percent = heyCyan.readGlasses()?.batteryPercent
        var putOff = false
        var askedMs = 0L
        try {
            while (percent?.let(FirmwareBatteryRule::allows) != true) {
                if (putOff) return false
                waitingForBattery = true
                GlassesUpdateHub.waitForBattery(percent) {
                    putOff = true
                    later()
                }
                delay(QUIET_POLL_MS)
                askedMs += QUIET_POLL_MS
                percent = if (askedMs >= BATTERY_RECHECK_MS) heyCyan.readGlasses()?.batteryPercent.also { askedMs = 0L }
                else heyCyan.knownGlasses().batteryPercent
            }
            return !putOff
        } finally {
            waitingForBattery = false
            GlassesUpdateHub.stopWaitingForBattery()
        }
    }

    private suspend fun install(update: FoundFirmware) {
        val started = getString(Res.string.fw_offer_started) + " " + getString(Res.string.ios_fw_offer_keep_open)
        // The reason why it cannot start was already shown.
        if (updater.installOffered(update, ::showResult)) AppDialogs.toast(started, long = true)
    }

    private fun showResult(section: FamilyOtaUiState?) {
        val (title, message) = when {
            section?.stage == FamilyOtaStage.SUCCEEDED -> Res.string.fw_offer_done_title to Res.string.fw_offer_done_body
            section?.stage != FamilyOtaStage.FAILED -> return // stopped by the user
            // Most likely installed, but the glasses were not back in time.
            section.detail == FirmwareUpdater.UNCONFIRMED -> Res.string.fw_offer_sent_title to Res.string.fw_offer_sent_body
            else -> Res.string.fw_offer_failed_title to Res.string.fw_offer_failed_body
        }
        scope.launch { show(title, message) }
    }

    private suspend fun show(title: StringResource, message: StringResource) {
        val titleText = getString(title)
        val messageText = getString(message)
        val ok = getString(Res.string.fw_offer_ok)
        closeResult?.invoke()
        closeResult = AppDialogs.alert(title = titleText, message = messageText, confirm = AppDialogAction(ok))
    }

    private companion object {
        const val TAG = "IosFirmwareOffer"
        const val QUIET_POLL_MS = 2_000L
        const val BATTERY_RECHECK_MS = 120_000L
    }
}
