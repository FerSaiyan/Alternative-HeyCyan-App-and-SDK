package com.fersaiyan.cyanbridge.shared.devices.njy

enum class NjyLink { DISCONNECTED, CONNECTING, CONNECTED }

/** What the app knows about the connected Microwear W AI glasses. */
data class NjyState(
    val link: NjyLink = NjyLink.DISCONNECTED,
    val deviceAddress: String? = null,
    val deviceName: String? = null,
    val batteryPercent: Int? = null,
    val firmware: String? = null,
    val photoCount: Int? = null,
    val videoCount: Int? = null,
    val audioCount: Int? = null,
    val cameraMode: Int = CAMERA_IDLE,
    val lastError: String? = null,
) {
    val isConnected: Boolean get() = link == NjyLink.CONNECTED

    val isRecordingVideo: Boolean get() = cameraMode == CAMERA_VIDEO

    val isRecordingAudio: Boolean get() = cameraMode == CAMERA_AUDIO

    val connectionLabel: String
        get() = lastError ?: when (link) {
            NjyLink.DISCONNECTED -> "Microwear W AI disconnected"
            NjyLink.CONNECTING -> "Connecting to Microwear W AI"
            NjyLink.CONNECTED -> "Microwear W AI connected"
        }

    /** "2 photos / 1 videos / 0 audio", or null before the glasses reported their media. */
    val mediaCountsLabel: String?
        get() {
            val photos = photoCount ?: return null

            return "$photos photos / ${videoCount ?: 0} videos / ${audioCount ?: 0} audio"
        }

    /** The state after the glasses sent [message]. */
    fun after(message: NjyMessage): NjyState = when (message) {
        is NjyMessage.Battery -> copy(batteryPercent = message.percent)
        is NjyMessage.DeviceInfo -> copy(batteryPercent = message.batteryPercent, firmware = message.firmware)
        is NjyMessage.MediaCount -> copy(
            photoCount = message.photos,
            videoCount = message.videos,
            audioCount = message.audios,
        )
        is NjyMessage.CameraMode -> copy(cameraMode = message.mode)
        is NjyMessage.P2pStarted, is NjyMessage.MediaUrl, is NjyMessage.ButtonPressed -> this
    }

    private companion object {
        const val CAMERA_IDLE = 0
        const val CAMERA_VIDEO = 3
        const val CAMERA_AUDIO = 8
    }
}
