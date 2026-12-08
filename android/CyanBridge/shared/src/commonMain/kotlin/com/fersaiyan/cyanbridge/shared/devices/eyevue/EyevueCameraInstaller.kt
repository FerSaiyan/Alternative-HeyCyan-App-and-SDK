package com.fersaiyan.cyanbridge.shared.devices.eyevue

import kotlinx.coroutines.CancellationException
import kotlin.concurrent.Volatile
import kotlinx.coroutines.flow.first

/** The phone side of one camera-chip update; the Android implementation talks to the real glasses. */
interface EyevueCameraLink {
    /** Sends the enter-update command and returns the Wi-Fi name the glasses report, or null on timeout. */
    suspend fun enterUpdateMode(timeoutMs: Long): String?

    /** Joins the camera chip's Wi-Fi Direct group. */
    suspend fun joinNetwork(ssid: String): Result<Unit>

    /**
     * Sends [image] as the request body. [onProgress] reports the bytes handed to the network. A failure after
     * every byte was sent is reported as [UploadOutcome.SentNoReply]: the glasses may still be writing.
     */
    suspend fun upload(image: ByteArray, cancelRequested: () -> Boolean, onProgress: (sent: Long, total: Long) -> Unit): UploadOutcome

    /**
     * Waits for the update result over Bluetooth; null on timeout. Only a notification that arrived after
     * [upload] started counts: the glasses send the same notification (value 1) when they enter the update
     * mode, before any image was sent.
     */
    suspend fun awaitResult(timeoutMs: Long): Boolean?

    suspend fun reportCameraVersion(version: String)

    /** Ends the camera chip's Wi-Fi mode (after a failure or a cancel before anything was written). */
    suspend fun endUpdateMode()

    /** Leaves the Wi-Fi Direct group and gives the phone's Wi-Fi back. Never throws. */
    suspend fun leaveNetwork()
}

sealed interface UploadOutcome {
    /** The glasses answered the upload. */
    data object Answered : UploadOutcome

    /** Every byte was sent but no answer arrived (the vendor app treats this as sent, too). */
    data object SentNoReply : UploadOutcome

    data object Cancelled : UploadOutcome

    /** Not every byte arrived: nothing was written. */
    data class Failed(val message: String) : UploadOutcome
}

enum class EyevueCameraStage {
    STARTING_WIFI,
    JOINING_WIFI,
    SENDING,
    WRITING,
    FINISHING,
}

/** Progress of a camera-chip update ([percent] only while sending). */
data class EyevueCameraProgress(val stage: EyevueCameraStage, val percent: Int?, val cancelable: Boolean)

/** Whether the camera firmware may have changed when an update did not finish. */
enum class CameraFirmwareState {
    /** Nothing reached the camera chip's flash; it keeps its firmware. */
    UNCHANGED,

    /** The glasses reported that writing failed. */
    WRITE_FAILED,

    /** The image was sent but no result arrived. */
    UNKNOWN,
}

sealed interface EyevueCameraResult {
    data object Installed : EyevueCameraResult
    data object Cancelled : EyevueCameraResult
    data class Failed(val stage: EyevueCameraStage, val state: CameraFirmwareState, val message: String) : EyevueCameraResult
}

/**
 * Runs one camera-chip update over an [EyevueCameraLink]: enter the update mode, join the camera chip's
 * Wi-Fi, send the image, wait for the glasses' result, record the version. A cancel is honoured only until
 * the last byte is sent; after that the glasses write the image and the update must run to its end.
 */
class EyevueCameraInstaller(
    private val link: EyevueCameraLink,
    private val timing: Timing = Timing(),
) {
    data class Timing(
        val wifiStartMs: Long = 45_000L,
        val resultMs: Long = 240_000L,
    )

    suspend fun install(
        image: ByteArray,
        /** Stored on the glasses after a success, as the vendor app does; null leaves the stored value alone. */
        cameraVersionAfter: String?,
        cancelRequested: () -> Boolean,
        onProgress: (EyevueCameraProgress) -> Unit,
    ): EyevueCameraResult {
        var stage = EyevueCameraStage.STARTING_WIFI
        var modeEntered = false
        var sentAll = false
        try {
            onProgress(EyevueCameraProgress(stage, null, cancelable = true))
            if (cancelRequested()) return EyevueCameraResult.Cancelled
            modeEntered = true
            val ssid = link.enterUpdateMode(timing.wifiStartMs)
                ?: return unchanged(stage, "The glasses did not start their camera Wi-Fi. Make sure they are on and close to the phone, then try again.")
            if (cancelRequested()) return EyevueCameraResult.Cancelled
            stage = EyevueCameraStage.JOINING_WIFI
            onProgress(EyevueCameraProgress(stage, null, cancelable = true))
            link.joinNetwork(ssid).exceptionOrNull()?.let { error ->
                return unchanged(stage, "The phone could not join the glasses' camera Wi-Fi (${error.message ?: "no connection"}). Try again.")
            }
            stage = EyevueCameraStage.SENDING
            onProgress(EyevueCameraProgress(stage, 0, cancelable = true))
            var lastPercent = 0
            var writingShown = false
            val upload = link.upload(image, cancelRequested) { sent, total ->
                val percent = if (total <= 0) 0 else (sent * 100 / total).toInt().coerceIn(0, 100)
                if (sent >= total && total > 0) {
                    // Every byte is out: the glasses write the image now and answer when done.
                    if (!writingShown) {
                        writingShown = true
                        onProgress(EyevueCameraProgress(EyevueCameraStage.SENDING, 100, cancelable = false))
                        onProgress(EyevueCameraProgress(EyevueCameraStage.WRITING, null, cancelable = false))
                    }
                } else if (percent >= lastPercent + PROGRESS_STEP) {
                    lastPercent = percent
                    onProgress(EyevueCameraProgress(EyevueCameraStage.SENDING, percent, cancelable = true))
                }
            }
            when (upload) {
                UploadOutcome.Cancelled -> return EyevueCameraResult.Cancelled
                is UploadOutcome.Failed -> return unchanged(stage, "Sending the camera firmware failed (${upload.message}). Nothing was written; try again.")
                UploadOutcome.Answered, UploadOutcome.SentNoReply -> sentAll = true
            }
            stage = EyevueCameraStage.WRITING
            if (!writingShown) onProgress(EyevueCameraProgress(stage, null, cancelable = false))
            return when (link.awaitResult(timing.resultMs)) {
                true -> {
                    stage = EyevueCameraStage.FINISHING
                    onProgress(EyevueCameraProgress(stage, null, cancelable = false))
                    cameraVersionAfter?.let { runCatching { link.reportCameraVersion(it) } }
                    modeEntered = false
                    EyevueCameraResult.Installed
                }
                false -> EyevueCameraResult.Failed(
                    stage,
                    CameraFirmwareState.WRITE_FAILED,
                    "The glasses reported that the camera update failed. Keep them charged and next to the phone, " +
                        "reconnect them and install the same file again.",
                )
                null -> EyevueCameraResult.Failed(
                    stage,
                    CameraFirmwareState.UNKNOWN,
                    "The glasses did not confirm the camera update. Leave them switched on next to the phone for two " +
                        "minutes, then reconnect them and install the same file again.",
                )
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            return EyevueCameraResult.Failed(
                stage,
                if (sentAll) CameraFirmwareState.UNKNOWN else CameraFirmwareState.UNCHANGED,
                (error.message ?: "The camera update failed.") +
                    if (sentAll) " Leave the glasses on next to the phone for two minutes, then install the same file again."
                    else " Nothing was written; try again.",
            )
        } finally {
            // After a success the glasses switch the camera chip off themselves; otherwise end its Wi-Fi mode.
            if (modeEntered && !sentAll) runCatching { link.endUpdateMode() }
            link.leaveNetwork()
        }
    }

    private fun unchanged(stage: EyevueCameraStage, message: String) =
        EyevueCameraResult.Failed(stage, CameraFirmwareState.UNCHANGED, message)

    private companion object {
        const val PROGRESS_STEP = 5
    }
}

/** Which part of an EyeVue bundle goes first. */
enum class EyevueBundlePart(val wire: String) {
    BLUETOOTH("ble"),
    CAMERA("wifi"),
}

object EyevueBundleOrder {
    /**
     * The install order: the manifest's `install.order` when it names exactly the parts the bundle carries,
     * otherwise the vendor app's order (camera chip first, then Bluetooth: the Bluetooth update restarts the
     * glasses, and the camera chip needs the running Bluetooth firmware to start its Wi-Fi and report its result).
     */
    fun resolve(manifestOrder: List<String>, hasBluetooth: Boolean, hasCamera: Boolean): List<EyevueBundlePart> {
        val present = buildList {
            if (hasCamera) add(EyevueBundlePart.CAMERA)
            if (hasBluetooth) add(EyevueBundlePart.BLUETOOTH)
        }
        if (manifestOrder.isEmpty()) return present
        val named = manifestOrder.map { wire ->
            EyevueBundlePart.entries.firstOrNull { it.wire.equals(wire.trim(), ignoreCase = true) }
                ?: throw IllegalArgumentException("The firmware manifest names an unknown install step ($wire).")
        }
        require(named.toSet() == present.toSet() && named.size == present.size) {
            "The firmware manifest's install order does not match the files in the bundle."
        }
        return named
    }
}

/** How one part of an EyeVue bundle ended. */
sealed interface EyevuePartOutcome {
    data class Done(val detail: String) : EyevuePartOutcome
    data class Failed(val message: String) : EyevuePartOutcome
    data object Cancelled : EyevuePartOutcome
}

/** How a whole EyeVue bundle ended, with the line the user reads. */
data class EyevueBundleOutcome(
    val installed: List<EyevueBundlePart>,
    val failedPart: EyevueBundlePart?,
    val cancelled: Boolean,
    val message: String,
) {
    val success: Boolean get() = failedPart == null && !cancelled
}

/** Installs the parts of an EyeVue bundle one after the other and stops at the first one that does not finish. */
object EyevueBundleSequence {
    suspend fun run(order: List<EyevueBundlePart>, step: suspend (EyevueBundlePart) -> EyevuePartOutcome): EyevueBundleOutcome {
        val installed = mutableListOf<EyevueBundlePart>()
        val details = mutableListOf<String>()
        for (part in order) {
            when (val outcome = step(part)) {
                is EyevuePartOutcome.Done -> {
                    installed += part
                    details += outcome.detail
                }
                is EyevuePartOutcome.Failed -> return EyevueBundleOutcome(
                    installed, part, cancelled = false,
                    message = buildString {
                        if (installed.isNotEmpty()) append(installed.joinToString(" and ") { label(it) }.replaceFirstChar { it.uppercase() })
                            .append(" installed. ")
                        append("The ").append(label(part)).append(" did not install: ").append(outcome.message)
                        if (installed.isNotEmpty() || order.size > 1) append(" Install the same file again to finish.")
                    },
                )
                EyevuePartOutcome.Cancelled -> return EyevueBundleOutcome(
                    installed, null, cancelled = true,
                    message = if (installed.isEmpty()) "Stopped. The glasses keep the firmware they had."
                    else "Stopped after the ${installed.joinToString(" and ") { label(it) }}. Install the same file again to finish.",
                )
            }
        }
        return EyevueBundleOutcome(installed, null, cancelled = false, message = details.joinToString(" "))
    }

    fun label(part: EyevueBundlePart) = when (part) {
        EyevueBundlePart.BLUETOOTH -> "Bluetooth part"
        EyevueBundlePart.CAMERA -> "camera part"
    }
}

/**
 * Holds the camera-update result notification. The glasses send the same notification (value 1) when they
 * enter the update mode, before any image was sent, so a value counts only after [arm] (called when the
 * upload starts); earlier ones are dropped.
 */
class EyevueCameraResultLatch {
    private val result = kotlinx.coroutines.flow.MutableStateFlow<Boolean?>(null)
    @Volatile
    private var armed = false

    /** Drops earlier notifications and starts listening; call right before the image upload. */
    fun arm() {
        armed = true
        result.value = null
    }

    fun disarm() {
        armed = false
        result.value = null
    }

    /** Feeds a frame from the glasses; true when it was a camera-update notification. */
    fun onFrame(frame: EyevueFrame): Boolean {
        val written = EyevueCameraUpdateProtocol.parseCameraUpdateResult(frame) ?: return false
        if (armed) result.value = written
        return true
    }

    /** The result since [arm]; null on timeout. */
    suspend fun await(timeoutMs: Long): Boolean? =
        kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { result.first { it != null } }
}
