package com.fersaiyan.cyanbridge.shared.ota

import com.fersaiyan.cyanbridge.shared.customization.CustomizationFamily
import com.fersaiyan.cyanbridge.shared.devices.firmware.FamilyGlassesFirmware
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareCandidate
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareCheck
import com.fersaiyan.cyanbridge.shared.glasses.FamilyOtaEvent
import com.fersaiyan.cyanbridge.shared.glasses.GlassesUpdateProblem

/** How a transfer ended. */
sealed interface FirmwareInstallOutcome {
    /** The glasses came back and reported [version]. */
    data class Installed(val version: String) : FirmwareInstallOutcome

    /** Everything was sent, but the glasses did not come back in time to report their version. */
    data object Unconfirmed : FirmwareInstallOutcome
    data class Failed(val detail: String) : FirmwareInstallOutcome

    /** Stopped where the glasses keep the firmware they had. */
    data object Cancelled : FirmwareInstallOutcome
}

/** An update a server offers for the connected glasses. */
data class FoundFirmware(
    val version: String,
    val glasses: FamilyGlassesFirmware,
    val includesWifiPart: Boolean = false,
    val detail: String = "",
    /** The family's own offer, for [FirmwareInstaller.download]. */
    val offer: Any,
)

/** One glasses family's firmware path on the iPhone (Android has its own: ota/family and OtaCoordinator). */
interface FirmwareInstaller {
    val family: CustomizationFamily

    fun isConnected(): Boolean

    /** What is known without asking the glasses; fields are null until read. */
    fun knownGlasses(): FamilyGlassesFirmware

    /** Reads model, version and battery from the glasses; null when they do not answer. */
    suspend fun readGlasses(): FamilyGlassesFirmware?

    /** Sends the Wi-Fi chip's part of a customer's build; null when the family has none on the iPhone. */
    val wifiPart: WifiPartInstaller? get() = null

    /** True when a server is asked for updates. */
    val findsUpdates: Boolean

    /** The newer firmware offered for [glasses], or null when there is none. */
    suspend fun findUpdate(glasses: FamilyGlassesFirmware): FoundFirmware?

    /** The verified image of [found]. */
    suspend fun download(found: FoundFirmware, onProgress: (Int?) -> Unit): FirmwareCandidate

    /** The family's integrity, model and base-version rules. */
    fun check(candidate: FirmwareCandidate, glasses: FamilyGlassesFirmware): FirmwareCheck

    /**
     * Sends [candidate]. [cancelRequested] is polled; the installer stops only while stopping keeps the installed
     * firmware intact. It never starts over by itself after an answer it does not understand.
     */
    suspend fun install(
        candidate: FirmwareCandidate,
        targetVersion: String?,
        glasses: FamilyGlassesFirmware,
        cancelRequested: () -> Boolean,
        onEvent: (FamilyOtaEvent) -> Unit,
    ): FirmwareInstallOutcome
}

/** A refusal or failure whose message is shown to the user as is. */
class FirmwareUpdateException(message: String, val problem: GlassesUpdateProblem = GlassesUpdateProblem.OTHER) : Exception(message)
