package com.fersaiyan.cyanbridge.shared.ota

import com.fersaiyan.cyanbridge.shared.customization.CustomizationFamily
import com.fersaiyan.cyanbridge.shared.devices.GlassesIdentity
import com.fersaiyan.cyanbridge.shared.devices.firmware.FamilyFirmwareRules
import com.fersaiyan.cyanbridge.shared.devices.firmware.FamilyGlassesFirmware
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareCandidate
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareCheck
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareOrigin
import com.fersaiyan.cyanbridge.shared.devices.firmware.MoyoungOfficialFirmware
import com.fersaiyan.cyanbridge.shared.devices.firmware.MoyoungOtaOffer
import com.fersaiyan.cyanbridge.shared.glasses.FamilyOtaEvent
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungVersions
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** What [MoyoungFirmwareInstaller] needs of the connection to the glasses: MoYoung's SDK on each platform. */
interface MoyoungFirmwarePort {
    val isConnected: Boolean

    /** What is known without asking the glasses. */
    val knownVersions: MoyoungVersions?
    val knownBattery: Int?

    suspend fun readVersions(): MoyoungVersions?
    suspend fun readBattery(): Int?

    /** The glasses' Bluetooth address, which their update server asks for. */
    suspend fun bluetoothAddress(): String?

    /** What [openUpdateLink] and [reconnect] find these glasses by; null when they are not connected. */
    suspend fun identifier(): String?

    /** A connection of its own to the glasses' JieLi update service; null when they do not open one. */
    suspend fun openUpdateLink(identifier: String): RcspLink?
    fun closeUpdateLink()

    /** Lets [run] update the camera chip while nothing else uses the glasses' Wi-Fi. */
    suspend fun updateCamera(run: suspend (MoyoungCameraUpdatePort) -> MoyoungCameraUpdate.Result): MoyoungCameraUpdate.Result

    /** Tries once to connect to the restarted glasses. */
    suspend fun reconnect(identifier: String)
}

/**
 * MoYoung's official firmware, on Android and iPhone. The main chip takes it over JieLi RCSP like EyeVue
 * ([EyevueRcspUpdate]), the camera chip fetches it from the phone over the glasses' Wi-Fi ([MoyoungCameraUpdate]). Either
 * way only the version the glasses report afterwards proves the update. Written from MoYoung's SDK; not yet tried on real
 * glasses.
 */
class MoyoungFirmwareInstaller(
    private val port: MoyoungFirmwarePort,
    private val server: MoyoungUpdateServer,
    private val digests: FirmwareDigests,
) : FirmwareInstaller {
    override val family = CustomizationFamily.MOYOUNG
    override val findsUpdates = true

    override fun isConnected(): Boolean = port.isConnected

    override fun knownGlasses(): FamilyGlassesFirmware = glasses(port.knownVersions, port.knownBattery)

    override suspend fun readGlasses(): FamilyGlassesFirmware? {
        if (!port.isConnected) return null
        val versions = port.readVersions() ?: return null
        return glasses(versions, port.readBattery())
    }

    private fun glasses(versions: MoyoungVersions?, battery: Int?) = FamilyGlassesFirmware(
        family,
        modelCode = MoyoungOfficialFirmware.modelOf(versions?.firmware),
        firmwareVersion = versions?.firmware,
        batteryPercent = battery,
        identity = versions?.camera?.let { GlassesIdentity(cameraVersion = it) },
    )

    override suspend fun findUpdate(glasses: FamilyGlassesFirmware): FoundFirmware? {
        val address = port.bluetoothAddress()
            ?: throw FirmwareUpdateException("The glasses did not report their Bluetooth address. Reconnect them and try again.")
        val firmware = glasses.firmwareVersion ?: throw FirmwareUpdateException("The glasses did not report their firmware version.")
        val offer = server.check(address, firmware, glasses.identity?.cameraVersion) ?: return null
        return FoundFirmware(
            version = offer.version,
            glasses = glasses,
            detail = if (offer.cameraChip) "For the camera chip, over the glasses' Wi-Fi." else "For the main chip, over Bluetooth.",
            offer = offer,
        )
    }

    override suspend fun download(found: FoundFirmware, onProgress: (Int?) -> Unit): FirmwareCandidate {
        val offer = found.offer as MoyoungOtaOffer
        val image = server.download(offer, onProgress)
        return FirmwareCandidate(
            family = family,
            fileName = offer.url.substringBefore('?').substringAfterLast('/')
                .filter { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "._-" }.trim('.').ifEmpty { "firmware.bin" },
            image = image,
            sha256 = digests.sha256(image).toHexText(),
            origin = FirmwareOrigin.OFFICIAL,
            targetVersion = offer.version,
            cameraChip = offer.cameraChip,
        )
    }

    override fun check(candidate: FirmwareCandidate, glasses: FamilyGlassesFirmware): FirmwareCheck = FamilyFirmwareRules.check(candidate, glasses)

    override suspend fun install(
        candidate: FirmwareCandidate,
        targetVersion: String?,
        glasses: FamilyGlassesFirmware,
        cancelRequested: () -> Boolean,
        onEvent: (FamilyOtaEvent) -> Unit,
    ): FirmwareInstallOutcome {
        val identifier = port.identifier() ?: return FirmwareInstallOutcome.Failed("The glasses are not connected.")
        val problem = if (candidate.cameraChip) {
            installCamera(candidate, cancelRequested, onEvent)
        } else {
            installMain(identifier, candidate, cancelRequested, onEvent)
        }
        return problem ?: confirm(identifier, candidate, targetVersion, onEvent)
    }

    /** Null when the glasses took the image. */
    private suspend fun installMain(
        identifier: String,
        candidate: FirmwareCandidate,
        cancelRequested: () -> Boolean,
        onEvent: (FamilyOtaEvent) -> Unit,
    ): FirmwareInstallOutcome? {
        onEvent(FamilyOtaEvent.Installing(null, cancelable = true, detail = "Starting the update on the glasses…"))
        try {
            val link = port.openUpdateLink(identifier)
                ?: return FirmwareInstallOutcome.Failed("The glasses did not open their update connection.")
            val update = EyevueRcspUpdate(link)
            val info = update.readInfo() ?: return FirmwareInstallOutcome.Failed("The glasses did not answer on their update service.")
            // With a single copy of the firmware, a broken transfer would leave the glasses without any.
            if (!info.doubleBackup) {
                return FirmwareInstallOutcome.Failed(
                    "These glasses keep no second copy of their firmware, so CyanBridge does not update them. Use MoYoung's own app.",
                )
            }
            // The RCSP version has another format than the one MoYoung names its firmware by: [confirm] compares that.
            val outcome = update.install(candidate.image, targetVersion = null, cancelRequested) { event ->
                onEvent(
                    when (event) {
                        is EyevueRcspUpdate.Event.Sending ->
                            FamilyOtaEvent.Installing(event.percent, event.cancelable, "Sending the firmware to the glasses…")
                        EyevueRcspUpdate.Event.Restarting ->
                            FamilyOtaEvent.Reconnecting("The glasses are restarting as part of the update; reconnecting…")
                    },
                )
            }
            return when (outcome) {
                is FirmwareInstallOutcome.Installed, FirmwareInstallOutcome.Unconfirmed -> null
                is FirmwareInstallOutcome.Failed, FirmwareInstallOutcome.Cancelled -> outcome
            }
        } finally {
            port.closeUpdateLink()
        }
    }

    /** Null when the glasses have the image. */
    private suspend fun installCamera(
        candidate: FirmwareCandidate,
        cancelRequested: () -> Boolean,
        onEvent: (FamilyOtaEvent) -> Unit,
    ): FirmwareInstallOutcome? {
        val result = port.updateCamera { camera ->
            MoyoungCameraUpdate(camera).install(candidate.fileName, candidate.image, cancelRequested) { step, percent, cancelable ->
                onEvent(
                    FamilyOtaEvent.Installing(
                        percent,
                        cancelable,
                        when (step) {
                            MoyoungCameraUpdate.Step.ENTERING -> "The glasses open their Wi-Fi. When the phone asks to join it, accept."
                            MoyoungCameraUpdate.Step.JOINING -> "Joining the glasses' Wi-Fi. Accept if the phone asks."
                            MoyoungCameraUpdate.Step.SENDING -> "The glasses are fetching the camera firmware. Keep CyanBridge open."
                            MoyoungCameraUpdate.Step.WRITING -> "The glasses are installing the camera firmware. Keep them on and near the phone."
                        },
                    ),
                )
            }
        }
        return when (result) {
            is MoyoungCameraUpdate.Result.Sent -> null
            is MoyoungCameraUpdate.Result.Failed -> FirmwareInstallOutcome.Failed(result.message)
            MoyoungCameraUpdate.Result.Cancelled -> FirmwareInstallOutcome.Cancelled
        }
    }

    private suspend fun confirm(
        identifier: String,
        candidate: FirmwareCandidate,
        targetVersion: String?,
        onEvent: (FamilyOtaEvent) -> Unit,
    ): FirmwareInstallOutcome {
        onEvent(FamilyOtaEvent.Reconnecting("The glasses restart with the new firmware…"))
        var reported: String? = null
        withTimeoutOrNull(RESTART_WAIT_MS) {
            delay(RESTART_SETTLE_MS)
            while (reported == null || reported != targetVersion) {
                if (!port.isConnected) port.reconnect(identifier)
                delay(READ_AGAIN_MS)
                val versions = port.readVersions() ?: continue
                reported = (if (candidate.cameraChip) versions.camera else versions.firmware) ?: reported
            }
        }
        val version = reported
        return when (version) {
            null -> FirmwareInstallOutcome.Unconfirmed
            targetVersion -> FirmwareInstallOutcome.Installed(version)
            else -> FirmwareInstallOutcome.Failed("The glasses still report firmware $version, not $targetVersion. Keep them charged and check again later.")
        }
    }

    private companion object {
        const val RESTART_SETTLE_MS = 15_000L
        const val READ_AGAIN_MS = 8_000L
        const val RESTART_WAIT_MS = 180_000L
    }
}
