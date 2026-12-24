package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.ble.IosEyevueSession
import com.fersaiyan.cyanbridge.shared.devices.eyevue.CameraFirmwareState
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueCameraCheck
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueCameraInstallCheck
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueCameraInstaller
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueCameraLink
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueCameraProgress
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueCameraResult
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueCameraStage
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueCameraTarget
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueCameraUpdateProtocol
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueMediaProfile
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueWifiStart
import com.fersaiyan.cyanbridge.shared.devices.eyevue.UploadOutcome
import com.fersaiyan.cyanbridge.shared.devices.firmware.FamilyGlassesFirmware
import com.fersaiyan.cyanbridge.shared.glasses.FamilyOtaEvent
import com.fersaiyan.cyanbridge.shared.live.video.IosRtspSocket
import com.fersaiyan.cyanbridge.shared.ota.RawHttpUpload
import com.fersaiyan.cyanbridge.shared.ota.WifiFirmwarePart
import com.fersaiyan.cyanbridge.shared.ota.WifiPartInstaller
import com.fersaiyan.cyanbridge.shared.ota.WifiPartOutcome
import kotlinx.coroutines.delay

/**
 * The EyeVue camera chip's image from the iPhone: Android's checks ([EyevueCameraInstallCheck]) and order
 * ([EyevueCameraInstaller]) over the glasses' own hotspot instead of Wi-Fi Direct. The update mode on the hotspot was never
 * seen on glasses, so anything but the expected answers ends it before the image is sent.
 */
internal class IosEyevueCameraUpdate(private val session: () -> IosEyevueSession) : WifiPartInstaller {
    override suspend fun install(
        part: WifiFirmwarePart,
        glasses: FamilyGlassesFirmware,
        cancelRequested: () -> Boolean,
        onEvent: (FamilyOtaEvent) -> Unit,
    ): WifiPartOutcome {
        val eyevue = session()
        val spec = part.cameraSpec ?: return WifiPartOutcome.Failed("The firmware does not say which camera it is for, so it will not be installed.")
        val info = eyevue.readDeviceInfo()
        val state = eyevue.state.value
        val target = EyevueCameraTarget(
            project = state.project,
            modelCode = listOfNotNull(state.project, state.customer).joinToString("").ifBlank { null },
            // Unlike Android, an unknown camera version refuses too: see below.
            cameraVersion = info?.cameraVersion,
            cameraClass = null,
            batteryPercent = eyevue.readBattery(),
            busyReason = when {
                state.isRecording -> "Stop the recording on the glasses first."
                eyevue.photoTransferActive.value -> "Wait until the photo transfer ends."
                else -> null
            },
        )
        val check = EyevueCameraInstallCheck.check(part.image, part.sha256, spec, target)
        if (check is EyevueCameraCheck.Refused) return WifiPartOutcome.Failed(check.reason)
        if (spec.baseCameraVersion == null || target.cameraVersion == null) {
            return WifiPartOutcome.Failed("CyanBridge cannot confirm that this camera firmware fits these glasses, so it was not sent.")
        }
        return when (val result = EyevueCameraInstaller(Link(eyevue)).install(part.image, part.versionAfter, cancelRequested) { onEvent(event(it)) }) {
            EyevueCameraResult.Installed -> WifiPartOutcome.Installed
            EyevueCameraResult.Cancelled -> WifiPartOutcome.Cancelled
            is EyevueCameraResult.Failed -> WifiPartOutcome.Failed(
                result.message + if (result.state == CameraFirmwareState.UNCHANGED) "" else " Until then the camera may not work; the rest of the glasses keep working.",
            )
        }
    }

    private fun event(progress: EyevueCameraProgress): FamilyOtaEvent = FamilyOtaEvent.Installing(
        progress.percent,
        progress.cancelable,
        when (progress.stage) {
            EyevueCameraStage.STARTING_WIFI -> "Camera part: starting the glasses' camera Wi-Fi…"
            EyevueCameraStage.JOINING_WIFI -> "Camera part: connecting to the glasses' camera Wi-Fi…"
            EyevueCameraStage.SENDING -> "Camera part: sending ${progress.percent ?: 0}%"
            EyevueCameraStage.WRITING -> "Camera part: the glasses are writing the firmware. Keep them on and next to the phone (up to 4 minutes)."
            EyevueCameraStage.FINISHING -> "Camera part: finishing…"
        },
    )

    private class Link(private val eyevue: IosEyevueSession) : EyevueCameraLink {
        private val network = IosGlassesNetwork()
        private var joinAsked = false

        override suspend fun enterUpdateMode(timeoutMs: Long): String? = when (val start = eyevue.startCameraUpdateHotspot(timeoutMs)) {
            is EyevueWifiStart.Name -> start.ssid
            EyevueWifiStart.Refused -> error("The glasses refused the camera update. Charge them to at least 50% first.")
            else -> null
        }

        override suspend fun joinNetwork(ssid: String): Result<Unit> {
            joinAsked = true
            network.join(ssid, EyevueCameraUpdateProtocol.WIFI_PASSPHRASE)?.let { return failed(it) }
            // The image goes only to an address in the glasses' network that answers like their camera chip.
            repeat(REACH_TRIES) {
                if (network.isOnNetworkOf(HOST)) {
                    val answer = network.get(PROFILE.manifestUrl)
                    if (answer != null && answer.isSuccessful && !answer.body.contains("<html", ignoreCase = true)) return Result.success(Unit)
                }
                delay(REACH_POLL_MS)
            }
            return failed("the glasses' camera chip did not answer")
        }

        private fun failed(reason: String) = Result.failure<Unit>(IllegalStateException(reason))

        override suspend fun upload(image: ByteArray, cancelRequested: () -> Boolean, onProgress: (sent: Long, total: Long) -> Unit): UploadOutcome {
            if (!eyevue.state.value.isConnected) return UploadOutcome.Failed("the Bluetooth link is lost")
            // The notice of the update mode uses the same frame as the result; only what follows counts.
            eyevue.armCameraUpdateResult()
            return RawHttpUpload.post(
                IosRtspSocket(wifiOnly = true), HOST, EyevueCameraUpdateProtocol.UPLOAD_PATH,
                EyevueCameraUpdateProtocol.UPLOAD_CONTENT_TYPE, image, cancelRequested, onProgress,
            )
        }

        override suspend fun awaitResult(timeoutMs: Long): Boolean? = eyevue.awaitCameraUpdateResult(timeoutMs)

        override suspend fun reportCameraVersion(version: String) {
            eyevue.storeCameraVersion(version)
        }

        override suspend fun endUpdateMode() {
            eyevue.endWifi(EyevueCameraUpdateProtocol.buildEndWifiModePacket())
        }

        override suspend fun leaveNetwork() {
            if (joinAsked) runCatching { network.leave() }
        }
    }

    private companion object {
        /** The hotspot models' profile; its address is where the media sync finds the camera chip. */
        val PROFILE = EyevueMediaProfile.fromProject(null).onHotspot()
        val HOST = PROFILE.baseIp
        const val REACH_TRIES = 20
        const val REACH_POLL_MS = 1_000L
    }
}
