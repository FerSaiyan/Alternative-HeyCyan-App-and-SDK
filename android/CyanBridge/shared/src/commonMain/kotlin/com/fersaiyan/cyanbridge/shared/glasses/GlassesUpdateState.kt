package com.fersaiyan.cyanbridge.shared.glasses

import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareBatteryRule
import com.fersaiyan.cyanbridge.shared.ota.FirmwareUpdater
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Where a glasses firmware update is, in the words of the person who waits for it. */
enum class GlassesUpdateStep {
    PREPARING,
    DOWNLOADING,
    SENDING,

    /** The glasses write the image themselves; nothing can stop that and they report no useful percentage. */
    INSTALLING,
    CHECKING,
    STOPPING,
    DONE,

    /** Sent, but the glasses did not report the new version in time. */
    UNCONFIRMED,
    FAILED,
    ;

    val isRunning: Boolean get() = this < DONE
}

/** Why an update failed, as far as the user can do something about it. */
enum class GlassesUpdateProblem { BATTERY, DOWNLOAD, WIFI_OFF, WIFI, BLUETOOTH, OTHER }

/** The glasses screen's update card, for every family. */
data class GlassesUpdateUiState(
    val step: GlassesUpdateStep,
    /** 0..100 while downloading or sending; null for work without a known amount. */
    val percent: Int? = null,
    val downloadedBytes: Long? = null,
    val totalBytes: Long? = null,
    /** 1 or 2 of an update for both chips; null for one chip. */
    val part: Int? = null,
    val installMinutes: Int? = null,
    val canCancel: Boolean = false,
    val problem: GlassesUpdateProblem = GlassesUpdateProblem.OTHER,
    /** With [GlassesUpdateProblem.BATTERY]; null when it could not be read. */
    val batteryPercent: Int? = null,
    /** The family's own reason (English, like its firmware section), instead of the general one. */
    val detail: String? = null,
)

/** An update is ready, but the glasses battery is below the minimum or ([percent] null) could not be read. */
data class GlassesUpdateBatteryUiState(val percent: Int?)

/**
 * The state behind the update cards. It belongs to the process, like the update itself: a new screen shows the update
 * another one started. HeyCyan on Android publishes here; the other families' card comes from [FamilyOtaUiState].
 */
object GlassesUpdateHub {
    private val _update = MutableStateFlow<GlassesUpdateUiState?>(null)
    val update: StateFlow<GlassesUpdateUiState?> = _update.asStateFlow()

    private val _battery = MutableStateFlow<GlassesUpdateBatteryUiState?>(null)
    val battery: StateFlow<GlassesUpdateBatteryUiState?> = _battery.asStateFlow()
    private var onLater: (() -> Unit)? = null

    fun publish(update: GlassesUpdateUiState?) {
        _update.value = update
    }

    /** Closes the card of an update that ended. */
    fun dismiss() {
        if (_update.value?.step?.isRunning != true) _update.value = null
    }

    /** A found update waits for the battery; [onLater] is "Remind me later". */
    fun waitForBattery(percent: Int?, onLater: () -> Unit) {
        this.onLater = onLater
        _battery.value = GlassesUpdateBatteryUiState(percent)
    }

    fun stopWaitingForBattery() {
        onLater = null
        _battery.value = null
    }

    fun later() {
        val action = onLater
        stopWaitingForBattery()
        action?.invoke()
    }
}

/** The card for the families whose update runs in the firmware section (EyeVue, TuneBuds; on the iPhone HeyCyan too). */
fun FamilyOtaUiState.updateCard(): GlassesUpdateUiState? {
    fun card(step: GlassesUpdateStep, percent: Int? = null) = GlassesUpdateUiState(step, percent, canCancel = canCancel)
    return when (stage) {
        FamilyOtaStage.IDLE, FamilyOtaStage.CHECKING, FamilyOtaStage.UP_TO_DATE, FamilyOtaStage.UPDATE_AVAILABLE, FamilyOtaStage.CANCELLED -> null
        FamilyOtaStage.PREPARING, FamilyOtaStage.VALIDATING -> card(GlassesUpdateStep.PREPARING)
        FamilyOtaStage.DOWNLOADING -> card(GlassesUpdateStep.DOWNLOADING, progress)
        FamilyOtaStage.INSTALLING -> when {
            progress != null -> card(GlassesUpdateStep.SENDING, progress)
            installCancelable -> card(GlassesUpdateStep.PREPARING)
            else -> card(GlassesUpdateStep.INSTALLING)
        }
        FamilyOtaStage.RECONNECTING -> card(GlassesUpdateStep.CHECKING)
        FamilyOtaStage.SUCCEEDED -> card(GlassesUpdateStep.DONE)
        FamilyOtaStage.FAILED -> if (detail == FirmwareUpdater.UNCONFIRMED) {
            card(GlassesUpdateStep.UNCONFIRMED)
        } else {
            GlassesUpdateUiState(
                GlassesUpdateStep.FAILED,
                problem = problem,
                // The section keeps the last known level when the glasses stop answering; that one was enough.
                batteryPercent = batteryPercent?.takeUnless(FirmwareBatteryRule::allows),
                detail = detail.takeIf { it.isNotBlank() && problem == GlassesUpdateProblem.OTHER },
            )
        }
    }
}
