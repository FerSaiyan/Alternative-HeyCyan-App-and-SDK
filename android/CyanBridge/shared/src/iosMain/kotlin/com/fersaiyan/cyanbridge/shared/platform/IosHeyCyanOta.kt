package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.ota.FirmwareIdentity
import com.fersaiyan.cyanbridge.ota.CyanBridgeLineOffer
import com.fersaiyan.cyanbridge.ota.isExactFirmwareBaseMatch
import com.fersaiyan.cyanbridge.shared.ble.BleConnectionState
import com.fersaiyan.cyanbridge.shared.ble.IosBleManager
import com.fersaiyan.cyanbridge.shared.ble.VendorDfuCallback
import com.fersaiyan.cyanbridge.shared.ble.VendorGlassesBridge
import com.fersaiyan.cyanbridge.shared.ble.VendorVersionInfo
import com.fersaiyan.cyanbridge.shared.ble.awaitBattery
import com.fersaiyan.cyanbridge.shared.ble.awaitClassicMac
import com.fersaiyan.cyanbridge.shared.ble.awaitDfuStep
import com.fersaiyan.cyanbridge.shared.ble.awaitVersion
import com.fersaiyan.cyanbridge.shared.customization.CustomizationFamily
import com.fersaiyan.cyanbridge.shared.devices.GlassesIdentity
import com.fersaiyan.cyanbridge.shared.devices.firmware.FamilyGlassesFirmware
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareCandidate
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareCheck
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareOrigin
import com.fersaiyan.cyanbridge.shared.glasses.FamilyOtaEvent
import com.fersaiyan.cyanbridge.shared.ota.CyanBridgeLineServer
import com.fersaiyan.cyanbridge.shared.ota.DfuReply
import com.fersaiyan.cyanbridge.shared.ota.FirmwareInstallOutcome
import com.fersaiyan.cyanbridge.shared.ota.FirmwareInstaller
import com.fersaiyan.cyanbridge.shared.ota.FoundFirmware
import com.fersaiyan.cyanbridge.shared.ota.HeyCyanBluetoothUpdate
import com.fersaiyan.cyanbridge.shared.ota.HeyCyanDfuPort
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * HeyCyan's Bluetooth firmware on the iPhone (Android: CyanBridgeLineUpdate and OtaCoordinator, Bluetooth only),
 * through QCSDK's documented update calls. The Wi-Fi chip's image: [IosHeyCyanWifiPart], behind its own gate.
 */
internal class IosHeyCyanOta(
    private val bleManager: IosBleManager,
    private val vendor: () -> VendorGlassesBridge?,
    /** Bluetooth hardware and firmware versions read on this connection. */
    private val bleVersions: () -> Pair<String, String>?,
    private val batteryPercent: () -> Int?,
) : FirmwareInstaller {
    override val family = CustomizationFamily.HEYCYAN
    override val findsUpdates = true
    override val wifiPart = IosHeyCyanWifiPart(vendor) { IosHeyCyanCameraVersions.forget(bleManager.connectedDeviceMac.value) }

    private val server = CyanBridgeLineServer(
        http = IosFamilyOtaHttp,
        digests = IosFamilyOtaDigests,
        relayBaseUrl = { IosProAccountPlatform.relayBaseUrl },
        apiToken = { IosProAccountPlatform.apiToken() },
    )

    /** The last full version answer of this connection. */
    private var versions: VendorVersionInfo? = null

    override fun isConnected(): Boolean = vendor() != null

    override fun knownGlasses(): FamilyGlassesFirmware {
        val known = bleVersions()
        val wifi = versions?.takeIf { it.hardware == known?.first && it.firmware == known.second }
        return firmware(known?.first, known?.second, wifi?.wifiFirmware, batteryPercent())
    }

    private fun firmware(hardware: String?, version: String?, wifiFirmware: String?, battery: Int?) = FamilyGlassesFirmware(
        family = family,
        modelCode = hardware?.trim()?.ifEmpty { null },
        firmwareVersion = version?.trim()?.ifEmpty { null },
        batteryPercent = battery,
        identity = GlassesIdentity(
            deviceModelCode = GlassesIdentity.modelCode(hardware),
            cameraVersion = GlassesIdentity.version(wifiFirmware),
        ),
    )

    /** All four versions, for customization. */
    suspend fun readVersions(): VendorVersionInfo? = vendor()?.awaitVersion()?.also {
        versions = it
        IosHeyCyanCameraVersions.onRead(bleManager.connectedDeviceMac.value, it.wifiFirmware)
    }

    fun bluetoothName(): String? = bleManager.connectedDeviceName

    /** The glasses' classic Bluetooth address, which a custom build is tied to. */
    suspend fun classicAddress(): String? = vendor()?.awaitClassicMac()

    override suspend fun readGlasses(): FamilyGlassesFirmware? {
        val read = readVersions() ?: return null
        return firmware(read.hardware, read.firmware, read.wifiFirmware, vendor()?.awaitBattery()?.first)
            .copy(wifiHardwareVersion = read.wifiHardware.trim().ifEmpty { null })
    }

    private fun identity(glasses: FamilyGlassesFirmware) =
        FirmwareIdentity(glasses.modelCode.orEmpty(), glasses.firmwareVersion.orEmpty())

    override suspend fun findUpdate(glasses: FamilyGlassesFirmware): FoundFirmware? =
        server.check(identity(glasses))?.let { FoundFirmware(it.targetFirmwareVersion, glasses, offer = it) }

    override suspend fun download(found: FoundFirmware, onProgress: (Int?) -> Unit): FirmwareCandidate {
        val offer = found.offer as CyanBridgeLineOffer
        val image = server.download(identity(found.glasses), offer, onProgress)
        return FirmwareCandidate(
            family = family,
            fileName = offer.filename,
            image = image,
            sha256 = offer.sha256,
            origin = FirmwareOrigin.OFFICIAL,
            baseFirmwareVersion = offer.baseFirmwareVersion,
            targetVersion = offer.targetFirmwareVersion,
        )
    }

    override fun check(candidate: FirmwareCandidate, glasses: FamilyGlassesFirmware): FirmwareCheck =
        HeyCyanBluetoothUpdate.check(candidate, glasses)

    override suspend fun install(
        candidate: FirmwareCandidate,
        targetVersion: String?,
        glasses: FamilyGlassesFirmware,
        cancelRequested: () -> Boolean,
        onEvent: (FamilyOtaEvent) -> Unit,
    ): FirmwareInstallOutcome {
        val identifier = bleManager.connectedDeviceMac.value
        val bridge = vendor()
        if (identifier == null || bridge == null) return FirmwareInstallOutcome.Failed("Bluetooth not connected to glasses")
        val update = HeyCyanBluetoothUpdate(QcsdkDfu(bridge))
        val result = update.send(candidate.image, cancelRequested) { percent ->
            onEvent(FamilyOtaEvent.Installing(percent, cancelable = true, detail = "Sending the firmware to the glasses…"))
        }
        return when (result) {
            HeyCyanBluetoothUpdate.Result.Cancelled -> FirmwareInstallOutcome.Cancelled
            is HeyCyanBluetoothUpdate.Result.Failed -> FirmwareInstallOutcome.Failed(result.detail)
            HeyCyanBluetoothUpdate.Result.Activated, HeyCyanBluetoothUpdate.Result.Unknown -> {
                onEvent(FamilyOtaEvent.Reconnecting("The glasses verified the firmware and restart with it…"))
                confirm(identifier, targetVersion)
            }
        }
    }

    /**
     * Waits for the restarted glasses and reads their version (Android: OtaBleReadiness, 120 s). The automatic reconnect
     * is off while the update holds the glasses, so this connects them itself.
     */
    private suspend fun confirm(identifier: String, targetVersion: String?): FirmwareInstallOutcome {
        versions = null
        withTimeoutOrNull(RESTART_TIMEOUT_MS) { bleManager.connectionState.first { it == BleConnectionState.DISCONNECTED } }
            ?: run {
                // The old link must end before the version read means anything.
                bleManager.disconnect()
                withTimeoutOrNull(DISCONNECT_TIMEOUT_MS) { bleManager.connectionState.first { it == BleConnectionState.DISCONNECTED } }
            }
        val installed = withTimeoutOrNull(RECONNECT_TIMEOUT_MS) {
            while (true) {
                if (vendor() == null) {
                    // The request stays with iOS after its time limit, so a slow restart is still caught.
                    runCatching { withTimeoutOrNull(CONNECT_TIMEOUT_MS) { bleManager.connect(identifier) } }
                }
                readVersions()?.firmware?.trim()?.takeIf { it.isNotEmpty() }?.let { return@withTimeoutOrNull it }
                delay(RETRY_DELAY_MS)
            }
            @Suppress("UNREACHABLE_CODE")
            null
        }
        // Still wanted, whatever the result: the normal reconnect goes on with it.
        if (vendor() == null) bleManager.keepConnected(identifier)
        return when {
            installed == null -> FirmwareInstallOutcome.Unconfirmed
            targetVersion == null || isExactFirmwareBaseMatch(targetVersion, installed) -> FirmwareInstallOutcome.Installed(installed)
            else -> FirmwareInstallOutcome.Failed("The glasses still report firmware $installed, not $targetVersion.")
        }
    }

    private inner class QcsdkDfu(private val bridge: VendorGlassesBridge) : HeyCyanDfuPort {
        /** The automatic reconnect is off meanwhile, so a lost link stays lost and the update ends. */
        override val isConnected: Boolean get() = vendor() === bridge && bleManager.isConnected()

        private suspend fun step(call: VendorGlassesBridge.(VendorDfuCallback) -> Unit): DfuReply {
            val problem = bridge.awaitDfuStep(call)
            return if (problem == null) DfuReply.Ok else DfuReply.Failed(problem)
        }

        override suspend fun start() = step { dfuStart(it) }

        override suspend fun describeImage(size: Int, checksum: Int, crc16: Int) = step { dfuDescribeImage(size, checksum, crc16, it) }

        override suspend fun sendBlock(number: Int, block: ByteArray) = step { dfuSendBlock(number, block.toNSData(), it) }

        override suspend fun verify() = step { dfuVerify(it) }

        override suspend fun activate() = step { dfuActivate(it) }
    }

    private companion object {
        const val RESTART_TIMEOUT_MS = 10_000L
        const val DISCONNECT_TIMEOUT_MS = 10_000L
        const val RECONNECT_TIMEOUT_MS = 120_000L
        const val CONNECT_TIMEOUT_MS = 30_000L
        const val RETRY_DELAY_MS = 5_000L
    }
}
