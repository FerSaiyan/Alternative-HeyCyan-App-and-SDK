package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.ble.IosBleManager
import com.fersaiyan.cyanbridge.shared.ble.IosEyevueSession
import com.fersaiyan.cyanbridge.shared.customization.CustomizationFamily
import com.fersaiyan.cyanbridge.shared.devices.GlassesIdentity
import com.fersaiyan.cyanbridge.shared.devices.eyevue.JieliRcsp
import com.fersaiyan.cyanbridge.shared.devices.eyevue.RcspTargetInfo
import com.fersaiyan.cyanbridge.shared.devices.firmware.EyevueOtaOffer
import com.fersaiyan.cyanbridge.shared.devices.firmware.FamilyFirmwareRules
import com.fersaiyan.cyanbridge.shared.devices.firmware.FamilyGlassesFirmware
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareCandidate
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareCheck
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareOrigin
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.shared.glasses.FamilyOtaEvent
import com.fersaiyan.cyanbridge.shared.ota.EyevueRcspUpdate
import com.fersaiyan.cyanbridge.shared.ota.EyevueUpdateServer
import com.fersaiyan.cyanbridge.shared.ota.FirmwareInstallOutcome
import com.fersaiyan.cyanbridge.shared.ota.FirmwareInstaller
import com.fersaiyan.cyanbridge.shared.ota.FirmwareUpdateException
import com.fersaiyan.cyanbridge.shared.ota.FoundFirmware
import com.fersaiyan.cyanbridge.shared.ota.RcspLink
import com.fersaiyan.cyanbridge.shared.ota.toHexText

/**
 * EyeVue firmware on the iPhone (Android: EyevueFirmwareInstaller and EyevueManager): model and battery over the
 * normal link, version and transfer over the JieLi service AE00 on [IosFamilyOtaLink]. The camera chip's image:
 * [IosEyevueCameraUpdate], behind its own gate.
 */
internal class IosEyevueOta(
    private val bleManager: IosBleManager,
    private val session: () -> IosEyevueSession,
    private val isLinked: () -> Boolean,
) : FirmwareInstaller {
    override val family = CustomizationFamily.EYEVUE
    override val findsUpdates = true
    override val wifiPart = IosEyevueCameraUpdate(session)

    private val server = EyevueUpdateServer(IosFamilyOtaHttp, IosFamilyOtaDigests)
    private val link = IosFamilyOtaLink(JieliRcsp.SERVICE_UUID, JieliRcsp.WRITE_UUID, JieliRcsp.NOTIFY_UUID)

    /** What the glasses answered over RCSP on this connection. */
    private var info: RcspTargetInfo? = null

    override fun isConnected(): Boolean = isLinked()

    override fun knownGlasses(): FamilyGlassesFirmware {
        val state = session().state.value
        return FamilyGlassesFirmware(
            family = family,
            modelCode = GlassesIdentity.eyevueModelCode(state.project, state.customer),
            firmwareVersion = info?.version?.let(EyevueRcspUpdate::shortVersion) ?: state.deviceInfo?.bluetoothVersion,
            batteryPercent = state.batteryPercent,
            identity = GlassesIdentity(
                deviceModelCode = GlassesIdentity.eyevueModelCode(state.project, state.customer),
                cameraVersion = GlassesIdentity.version(state.deviceInfo?.cameraVersion),
            ),
        )
    }

    /** The version only from RCSP, as on Android: it is what the update server and the update itself compare. */
    override suspend fun readGlasses(): FamilyGlassesFirmware? {
        if (!isConnected()) return null
        val read = readTarget() ?: return null
        val glasses = session()
        if (glasses.state.value.project.isNullOrBlank()) glasses.project()
        if (glasses.state.value.deviceInfo == null) glasses.readDeviceInfo()
        val battery = glasses.readBattery()
        return knownGlasses().copy(firmwareVersion = read.version?.let(EyevueRcspUpdate::shortVersion), batteryPercent = battery)
    }

    /** The RCSP target info (version, classic Bluetooth address); changes nothing on the glasses. */
    suspend fun readTarget(): RcspTargetInfo? {
        val identifier = bleManager.connectedDeviceMac.value ?: return null
        if (!link.open(identifier, OPEN_TIMEOUT_MS)) return null
        return EyevueRcspUpdate(RcspOverLink(identifier)).readInfo()?.also {
            info = it
            // Read only, also with "Check for updates": support reports tell which models have room for one firmware.
            DiagnosticEvents.info(
                DiagnosticSubsystem.BLE, "eyevue firmware room",
                mapOf(
                    "model" to knownGlasses().modelCode.orEmpty(),
                    "version" to it.version.orEmpty(),
                    "two_firmwares" to it.doubleBackup.toString(),
                    "needs_loader" to it.needBootLoader.toString(),
                    "update_mode" to it.mandatory.toString(),
                ),
            )
        }
    }

    fun bluetoothName(): String? = bleManager.connectedDeviceName

    /** The glasses are gone, or the user disconnected them: this link must not keep them. */
    fun release() {
        info = null
        link.close()
    }

    override suspend fun findUpdate(glasses: FamilyGlassesFirmware): FoundFirmware? {
        val model = glasses.modelCode ?: throw FirmwareUpdateException("The glasses did not report their model. Reconnect them and try again.")
        val version = glasses.firmwareVersion ?: throw FirmwareUpdateException("The glasses did not report their firmware version.")
        val offer = server.check(model, version) ?: return null
        return FoundFirmware(offer.version, glasses, offer.includesWifiPart, "EyeVue package: ${offer.packageName}", offer)
    }

    override suspend fun download(found: FoundFirmware, onProgress: (Int?) -> Unit): FirmwareCandidate {
        val offer = found.offer as EyevueOtaOffer
        val image = server.download(offer, onProgress)
        return FirmwareCandidate(
            family = family,
            fileName = offer.bleUrl.substringBefore('?').substringAfterLast('/'),
            image = image,
            sha256 = IosFamilyOtaDigests.sha256(image).toHexText(),
            origin = FirmwareOrigin.OFFICIAL,
            targetVersion = offer.version,
        )
    }

    override fun check(candidate: FirmwareCandidate, glasses: FamilyGlassesFirmware): FirmwareCheck =
        FamilyFirmwareRules.check(candidate, glasses)

    override suspend fun install(
        candidate: FirmwareCandidate,
        targetVersion: String?,
        glasses: FamilyGlassesFirmware,
        cancelRequested: () -> Boolean,
        onEvent: (FamilyOtaEvent) -> Unit,
    ): FirmwareInstallOutcome {
        val identifier = bleManager.connectedDeviceMac.value
        // With room for one firmware the old one is erased first, and an update that fails for good leaves glasses that
        // the iPhone cannot recover.
        val room = info ?: readTarget()
        if (room == null || !room.doubleBackup) {
            return FirmwareInstallOutcome.Failed(
                if (room == null) {
                    "The glasses did not say whether they can keep their firmware during the update. Nothing was sent."
                } else {
                    "These glasses have room for only one firmware, so an interrupted update could not be undone. Install it with CyanBridge on an Android phone."
                },
            )
        }
        if (identifier == null || !link.open(identifier, OPEN_TIMEOUT_MS)) {
            return FirmwareInstallOutcome.Failed("The update failed: the glasses have no JieLi update service")
        }
        try {
            return EyevueRcspUpdate(RcspOverLink(identifier)).install(candidate.image, targetVersion, cancelRequested) { event ->
                onEvent(
                    when (event) {
                        is EyevueRcspUpdate.Event.Sending ->
                            FamilyOtaEvent.Installing(event.percent, event.cancelable, "Sending the firmware to the glasses…")
                        EyevueRcspUpdate.Event.Restarting ->
                            FamilyOtaEvent.Reconnecting("The glasses are restarting as part of the update; reconnecting…")
                    },
                )
            }
        } finally {
            // The normal link takes the glasses back once the update no longer holds them (GlassesReconnectPolicy).
            info = null
            link.close()
        }
    }

    /** True while [link]'s current connection passed the RCSP authentication. */
    private var authenticated = false

    init {
        link.onLost = { authenticated = false }
    }

    private inner class RcspOverLink(private val identifier: String) : RcspLink {
        override val isConnected: Boolean get() = link.isOpen
        override var authenticated: Boolean by this@IosEyevueOta::authenticated
        override var onBytes: ((ByteArray) -> Unit)? by link::onBytes

        override suspend fun enable(): Boolean = link.isOpen

        override suspend fun write(data: ByteArray): Boolean = link.write(data)

        override suspend fun reopen(): Boolean {
            link.close()
            return link.open(identifier, OPEN_TIMEOUT_MS)
        }
    }

    private companion object {
        const val OPEN_TIMEOUT_MS = 12_000L
    }
}
