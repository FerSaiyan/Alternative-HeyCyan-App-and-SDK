package com.fersaiyan.cyanbridge.devices.eyevue

import android.content.Context
import android.util.Log
import com.fersaiyan.cyanbridge.audio.AudioSessionCoordinator
import com.fersaiyan.cyanbridge.glasses.GlassesSessionCoordinator
import com.fersaiyan.cyanbridge.shared.audio.AudioSessionKind
import com.fersaiyan.cyanbridge.shared.audio.AudioSessionState
import com.fersaiyan.cyanbridge.shared.devices.eyevue.CameraFirmwareState
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueCameraCheck
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueCameraImageSpec
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueCameraInstallCheck
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueCameraInstaller
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueCameraLink
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueCameraProgress
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueCameraResult
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueCameraStage
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueCameraTarget
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueCameraUpdateProtocol
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevuePartOutcome
import com.fersaiyan.cyanbridge.shared.devices.eyevue.UploadOutcome
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** A camera-chip image from a customization bundle, with what the bundle says about it. */
class EyevueCameraPart(val fileName: String, val bytes: ByteArray, val spec: EyevueCameraImageSpec)

/**
 * Installs an EyeVue camera-chip (Wi-Fi/camera) firmware image: the checks in [EyevueCameraInstallCheck], then
 * [EyevueCameraInstaller] over the vendor GATT link and the camera chip's Wi-Fi Direct group. Used by the
 * customization bundle install for its `wifi` file, next to [EyevueManager.installRcspFirmware] for the
 * Bluetooth `.ufw`.
 */
class EyevueCameraFirmwareInstaller(context: Context, private val manager: EyevueManager) {
    private val appContext = context.applicationContext

    /**
     * Checks and installs [part]. [cameraVersion] is the camera firmware version the glasses reported (null when
     * unknown). [holdsGlassesSession] is true when the caller already holds the firmware-update session.
     * [cameraVersionAfter] is stored on the glasses after a success.
     */
    suspend fun install(
        part: EyevueCameraPart,
        cameraVersion: String?,
        cameraVersionAfter: String?,
        holdsGlassesSession: Boolean,
        cancelRequested: () -> Boolean,
        onProgress: (EyevueCameraProgress) -> Unit,
    ): EyevuePartOutcome = withContext(Dispatchers.IO) {
        // After a Bluetooth update in the same bundle the glasses restart; give the link loop time to reconnect.
        withTimeoutOrNull(RECONNECT_WAIT_MS) { while (!manager.isConnected()) delay(1_000L) }
        if (!manager.isConnected()) return@withContext EyevuePartOutcome.Failed("Connect the EyeVue glasses, then install the same file again.")
        val lease = if (holdsGlassesSession) null else {
            GlassesSessionCoordinator.tryAcquireLease(GlassesSession.OTA)
                ?: return@withContext EyevuePartOutcome.Failed(
                    "Stop the media sync, live preview or other update first (${GlassesSessionCoordinator.currentSession()?.label ?: "busy"}).",
                )
        }
        try {
            if (manager.state.value.project.isNullOrBlank()) runCatching { manager.awaitProject(timeoutMs = 8_000L) }
            val battery = runCatching { manager.awaitBatteryPercent(timeoutMs = 5_000L) }.getOrNull()
            val reportedCamera = runCatching { manager.awaitCameraFirmwareVersion() }.getOrNull() ?: cameraVersion
            val state = manager.state.value
            val target = EyevueCameraTarget(
                project = state.project,
                modelCode = listOfNotNull(state.project, state.customer).joinToString("").ifBlank { null },
                cameraVersion = reportedCamera,
                cameraClass = null,
                batteryPercent = battery,
                busyReason = busyReason(holdsGlassesSession),
            )
            val sha = sha256Hex(part.bytes)
            when (val check = EyevueCameraInstallCheck.check(part.bytes, sha, part.spec, target)) {
                is EyevueCameraCheck.Refused -> return@withContext EyevuePartOutcome.Failed(check.reason)
                is EyevueCameraCheck.Accepted -> Log.i(
                    TAG,
                    "Camera firmware ${part.fileName} (${part.bytes.size} B, sha256 $sha, ${check.info.cameraClass}) " +
                        "for ${target.modelCode}, camera ${reportedCamera ?: "?"}, battery ${target.batteryPercent}%",
                )
            }
            val link = AndroidEyevueCameraLink(appContext, manager)
            when (val result = EyevueCameraInstaller(link).install(part.bytes, cameraVersionAfter, cancelRequested, onProgress)) {
                EyevueCameraResult.Installed -> EyevuePartOutcome.Done(
                    "The camera part is installed; the camera starts the new firmware the next time it is used.",
                )
                EyevueCameraResult.Cancelled -> EyevuePartOutcome.Cancelled
                is EyevueCameraResult.Failed -> {
                    Log.w(TAG, "Camera firmware update failed at ${result.stage} (${result.state}): ${result.message}")
                    EyevuePartOutcome.Failed(
                        result.message + when (result.state) {
                            CameraFirmwareState.UNCHANGED -> ""
                            CameraFirmwareState.WRITE_FAILED, CameraFirmwareState.UNKNOWN ->
                                " Until then the camera may not work; the rest of the glasses keep working."
                        },
                    )
                }
            }
        } finally {
            lease?.let { GlassesSessionCoordinator.release(it) }
        }
    }

    /** Capture, recording, Live or another transfer on the glasses; null when they are free. */
    private fun busyReason(holdsGlassesSession: Boolean): String? {
        val state = manager.state.value
        val session = GlassesSessionCoordinator.currentSession()
        return when {
            state.isVideoRecording || state.isAudioRecording -> "Stop the recording on the glasses first."
            manager.photoTransferActive.value -> "Wait until the photo transfer ends."
            !holdsGlassesSession && session != null && session != GlassesSession.OTA -> "Stop the ${session.label} first."
            AudioSessionCoordinator.snapshot().any { it.kind in BUSY_AUDIO && it.state != AudioSessionState.ENDED } ->
                "Wait until the voice question, Gemini Live or recording ends."
            else -> null
        }
    }

    private fun sha256Hex(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    companion object {
        private const val TAG = "EyevueCameraFw"
        private const val RECONNECT_WAIT_MS = 90_000L
        private val BUSY_AUDIO = setOf(AudioSessionKind.VOICE_COMMAND, AudioSessionKind.CONVERSATION, AudioSessionKind.RECORDING)

        /** A short line for [progress], for progress text and TalkBack. */
        fun describe(progress: EyevueCameraProgress): String = when (progress.stage) {
            EyevueCameraStage.STARTING_WIFI -> "Camera part: starting the glasses' camera Wi-Fi…"
            EyevueCameraStage.JOINING_WIFI -> "Camera part: connecting to the glasses' camera Wi-Fi…"
            EyevueCameraStage.SENDING -> "Camera part: sending ${progress.percent ?: 0}%"
            EyevueCameraStage.WRITING -> "Camera part: the glasses are writing the firmware. Keep them on and next to the phone (up to 4 minutes)."
            EyevueCameraStage.FINISHING -> "Camera part: finishing…"
        }
    }
}

/** [EyevueCameraLink] over [EyevueManager] (Bluetooth) and [EyevueWifiTransport] + HTTP (Wi-Fi Direct). */
private class AndroidEyevueCameraLink(context: Context, private val manager: EyevueManager) : EyevueCameraLink {
    private val transport = EyevueWifiTransport(context)

    override suspend fun enterUpdateMode(timeoutMs: Long): String? = manager.enterCameraUpdateAndAwaitSsid(timeoutMs)

    override suspend fun joinNetwork(ssid: String): Result<Unit> = transport.connect(
        mode = EyevueWifiMode.P2P,
        ssid = ssid,
        password = EyevueCameraUpdateProtocol.WIFI_PASSPHRASE,
        baseIp = EyevueCameraUpdateProtocol.DEFAULT_HOST,
    ).map { }

    override suspend fun upload(
        image: ByteArray,
        cancelRequested: () -> Boolean,
        onProgress: (sent: Long, total: Long) -> Unit,
    ): UploadOutcome = withContext(Dispatchers.IO) {
        var sent = 0L
        val body = object : RequestBody() {
            override fun contentType() = EyevueCameraUpdateProtocol.UPLOAD_CONTENT_TYPE.toMediaType()
            override fun contentLength() = image.size.toLong()
            override fun writeTo(sink: BufferedSink) {
                var offset = 0
                while (offset < image.size) {
                    if (cancelRequested()) throw CancelledUpload()
                    val n = minOf(CHUNK, image.size - offset)
                    sink.write(image, offset, n)
                    offset += n
                    sent = offset.toLong()
                    onProgress(sent, image.size.toLong())
                }
                sink.flush()
            }
        }
        // The glasses' update-mode notice uses the result notification too; only what follows the upload counts.
        manager.armCameraUpdateResult()
        val request = Request.Builder()
            .url(EyevueCameraUpdateProtocol.uploadUrl())
            .header("Connection", "close")
            .post(body)
            .build()
        try {
            CLIENT.newCall(request).execute().use { response ->
                Log.i(TAG, "Camera firmware upload answered HTTP ${response.code}")
            }
            UploadOutcome.Answered
        } catch (cancelled: CancelledUpload) {
            UploadOutcome.Cancelled
        } catch (error: IOException) {
            if (error is CancelledUpload || error.cause is CancelledUpload) return@withContext UploadOutcome.Cancelled
            if (sent >= image.size) {
                // The camera chip answers only after writing; the result comes over Bluetooth.
                Log.i(TAG, "Camera firmware fully sent; no HTTP answer (${error.message})")
                UploadOutcome.SentNoReply
            } else {
                UploadOutcome.Failed(error.message ?: "connection lost")
            }
        }
    }

    override suspend fun awaitResult(timeoutMs: Long): Boolean? = manager.awaitCameraUpdateResult(timeoutMs)

    override suspend fun reportCameraVersion(version: String) {
        manager.sendCameraVersion(version)
    }

    override suspend fun endUpdateMode() {
        manager.endCameraUpdateMode()
    }

    override suspend fun leaveNetwork() {
        runCatching { transport.disconnect() }
    }

    private class CancelledUpload : IOException("cancelled")

    private companion object {
        const val TAG = "EyevueCameraFw"
        const val CHUNK = 16 * 1024
        val CLIENT: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            // The camera chip may answer only after it has written the image; the Bluetooth result is what
            // counts, so a missing answer after the last byte is not a failure (the vendor app waits 30 s).
            .readTimeout(60, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }
}
