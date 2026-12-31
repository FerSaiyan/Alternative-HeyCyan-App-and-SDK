package com.fersaiyan.cyanbridge.ota.family

import android.content.Context
import com.fersaiyan.cyanbridge.devices.moyoung.MoyoungW620Manager
import com.fersaiyan.cyanbridge.shared.customization.CustomizationFamily
import com.fersaiyan.cyanbridge.shared.devices.GlassesIdentity
import com.fersaiyan.cyanbridge.shared.devices.firmware.FamilyGlassesFirmware
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareCandidate
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareOrigin
import com.fersaiyan.cyanbridge.shared.devices.firmware.MoyoungOfficialFirmware
import com.fersaiyan.cyanbridge.shared.devices.firmware.MoyoungOtaOffer
import com.fersaiyan.cyanbridge.shared.glasses.FamilyOtaEvent
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungVersions
import com.fersaiyan.cyanbridge.shared.ota.EyevueRcspUpdate
import com.fersaiyan.cyanbridge.shared.ota.FirmwareInstallOutcome
import com.fersaiyan.cyanbridge.shared.ota.FoundFirmware
import com.fersaiyan.cyanbridge.ui.hasWifiP2pPermission
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * MoYoung: official firmware only. The main chip takes it over JieLi RCSP like EyeVue ([EyevueRcspUpdate]), the camera chip
 * fetches it from this phone over the glasses' Wi-Fi. Written from MoYoung's SDK; not yet tried on real glasses.
 */
internal class MoyoungFirmwareInstaller(private val context: Context, private val manager: () -> MoyoungW620Manager) : FamilyFirmwareInstaller {
    override val family = CustomizationFamily.MOYOUNG

    override fun isConnected(): Boolean = manager().isConnected()

    override fun knownBatteryPercent(): Int? = manager().state.value.batteryPercent

    override fun knownGlasses(): FamilyGlassesFirmware {
        val state = manager().state.value
        val versions = state.versions?.let(MoyoungVersions::parse)
            ?: state.deviceAddress?.let { MoyoungW620Manager.knownVersions(context, it) }
        return glasses(versions, state.batteryPercent)
    }

    override suspend fun readGlasses(): FamilyGlassesFirmware? {
        val moyoung = manager()
        val versions = moyoung.readVersions()?.let(MoyoungVersions::parse) ?: return null
        return glasses(versions, moyoung.readBattery())
    }

    private fun glasses(versions: MoyoungVersions?, battery: Int?) = FamilyGlassesFirmware(
        family,
        modelCode = MoyoungOfficialFirmware.modelOf(versions?.firmware),
        firmwareVersion = versions?.firmware,
        batteryPercent = battery,
        identity = versions?.camera?.let { GlassesIdentity(cameraVersion = it) },
    )

    override suspend fun findUpdate(glasses: FamilyGlassesFirmware): FoundFirmware? {
        val address = manager().state.value.deviceAddress ?: throw IOException("The glasses are not connected.")
        val firmware = glasses.firmwareVersion ?: throw IOException("The glasses did not report their firmware version.")
        val camera = glasses.identity?.cameraVersion
        val answer = post(MoyoungOfficialFirmware.CHECK_URL, MoyoungOfficialFirmware.requestBody(address, firmware, camera))
        val offer = MoyoungOfficialFirmware.parseOffer(answer, firmware, camera) ?: return null
        return FoundFirmware(
            version = offer.version,
            glasses = glasses,
            detail = if (offer.cameraChip) "For the camera chip, over the glasses' Wi-Fi." else "For the main chip, over Bluetooth.",
            offer = offer,
        )
    }

    private fun post(url: String, body: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15_000
            conn.readTimeout = 20_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.outputStream.use { it.write(body.encodeToByteArray()) }
            val status = conn.responseCode
            if (status != HttpURLConnection.HTTP_OK) throw IOException("HTTP $status")
            return conn.inputStream.use { it.readBytes().decodeToString() }
        } catch (error: IOException) {
            throw IOException("Could not reach the MoYoung update server (${error.message ?: "no answer"}).", error)
        } finally {
            conn.disconnect()
        }
    }

    override suspend fun download(found: FoundFirmware, onProgress: (Int?) -> Unit): FirmwareCandidate {
        val offer = found.offer as MoyoungOtaOffer
        val image = OfficialFirmwareDownload.get(offer.url, MAX_IMAGE_BYTES, { _, _ -> MoyoungOfficialFirmware.expectation(offer) }, onProgress)
        return FirmwareCandidate(
            family = family,
            fileName = offer.url.substringBefore('?').substringAfterLast('/').filter { it.isLetterOrDigit() || it in "._-" }.ifEmpty { "firmware.bin" },
            image = image,
            sha256 = MessageDigest.getInstance("SHA-256").digest(image).joinToString("") { "%02x".format(it) },
            origin = FirmwareOrigin.OFFICIAL,
            targetVersion = offer.version,
            cameraChip = offer.cameraChip,
        )
    }

    override suspend fun install(
        candidate: FirmwareCandidate,
        targetVersion: String?,
        glasses: FamilyGlassesFirmware,
        cancelRequested: () -> Boolean,
        onEvent: (FamilyOtaEvent) -> Unit,
    ): InstallOutcome {
        val address = manager().state.value.deviceAddress ?: return InstallOutcome.Failed("The glasses are not connected.")
        val outcome = if (candidate.cameraChip) {
            installCamera(candidate, onEvent)
        } else {
            installMain(address, candidate, cancelRequested, onEvent)
        }
        return outcome ?: confirm(address, candidate, targetVersion, onEvent)
    }

    /** Null when the glasses took the image. */
    private suspend fun installMain(
        address: String,
        candidate: FirmwareCandidate,
        cancelRequested: () -> Boolean,
        onEvent: (FamilyOtaEvent) -> Unit,
    ): InstallOutcome? {
        onEvent(FamilyOtaEvent.Installing(null, cancelable = true, detail = "Starting the update on the glasses…"))
        val link = JieliRcspGattLink(context, address)
        try {
            if (!link.open()) return InstallOutcome.Failed("The glasses did not open their update connection.")
            val update = EyevueRcspUpdate(link)
            val info = update.readInfo() ?: return InstallOutcome.Failed("The glasses did not answer on their update service.")
            // With a single copy of the firmware, a broken transfer would leave the glasses without any.
            if (!info.doubleBackup) {
                return InstallOutcome.Failed("These glasses keep no second copy of their firmware, so CyanBridge does not update them. Use MoYoung's own app.")
            }
            val result = update.install(candidate.image, targetVersion = null, cancelRequested) { event ->
                onEvent(
                    when (event) {
                        is EyevueRcspUpdate.Event.Sending ->
                            FamilyOtaEvent.Installing(event.percent, event.cancelable, "Sending the firmware to the glasses…")
                        EyevueRcspUpdate.Event.Restarting ->
                            FamilyOtaEvent.Reconnecting("The glasses are restarting as part of the update; reconnecting…")
                    },
                )
            }
            return when (result) {
                is FirmwareInstallOutcome.Installed, FirmwareInstallOutcome.Unconfirmed -> null
                is FirmwareInstallOutcome.Failed -> InstallOutcome.Failed(result.detail)
                FirmwareInstallOutcome.Cancelled -> InstallOutcome.Cancelled
            }
        } finally {
            link.close()
        }
    }

    /** Null when the glasses said they installed the image. */
    private suspend fun installCamera(candidate: FirmwareCandidate, onEvent: (FamilyOtaEvent) -> Unit): InstallOutcome? {
        val file = File(context.cacheDir, "moyoung_ota").apply { mkdirs() }.resolve(candidate.fileName)
        try {
            if (!hasWifiP2pPermission(context)) {
                return InstallOutcome.Failed("The camera chip needs Wi-Fi: allow CyanBridge to find nearby devices in Android's settings, then try again.")
            }
            file.writeBytes(candidate.image)
            onEvent(FamilyOtaEvent.Installing(null, cancelable = false, detail = "The glasses open their Wi-Fi; accept Android's question to join it…"))
            val problem = manager().installCameraFirmware(file) { percent ->
                onEvent(FamilyOtaEvent.Installing(percent, cancelable = false, detail = "The glasses fetch and install the camera firmware…"))
            }
            return problem?.let(InstallOutcome::Failed)
        } finally {
            file.delete()
        }
    }

    /** Only the version the restarted glasses report proves the update. */
    private suspend fun confirm(
        address: String,
        candidate: FirmwareCandidate,
        targetVersion: String?,
        onEvent: (FamilyOtaEvent) -> Unit,
    ): InstallOutcome {
        onEvent(FamilyOtaEvent.Reconnecting("The glasses restart with the new firmware…"))
        val reported = withTimeoutOrNull(RESTART_WAIT_MS) {
            delay(RESTART_SETTLE_MS)
            var version: String? = null
            while (version == null || version != targetVersion) {
                if (!manager().isConnected()) manager().connect(address, manager().state.value.deviceName)
                delay(RECONNECT_WAIT_MS)
                val versions = manager().readVersions()?.let(MoyoungVersions::parse)
                version = if (candidate.cameraChip) versions?.camera else versions?.firmware
            }
            version
        }
        return if (reported != null) {
            InstallOutcome.Installed(reported.takeUnless { candidate.cameraChip }, "Installed. The glasses report firmware $reported.")
        } else {
            InstallOutcome.Failed("Everything was sent, but the glasses did not report the new version yet. Reconnect them and check their version before anything else.")
        }
    }

    private companion object {
        const val MAX_IMAGE_BYTES = 64L * 1024 * 1024
        const val RESTART_SETTLE_MS = 15_000L
        const val RECONNECT_WAIT_MS = 8_000L
        const val RESTART_WAIT_MS = 180_000L
    }
}
