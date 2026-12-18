package com.fersaiyan.cyanbridge.shared.devices.njy

/**
 * NJY ("RuiYu") protocol of the glasses managed by MActive Pro: Microwear W AI 3 Pro and W AI 4.
 *
 * Frame: `BC command control length payload checksum`, checksum = sum(payload) & 0xFF.
 * Reverse-engineered from MActive Pro 2.0.8 logs and a W AI 3 Pro on firmware NJ-W0A-0.2.3.
 */
object NjyProtocol {
    const val SERVICE_UUID = "000001ff-3c17-d293-8e48-14fe2e4da212"
    const val WRITE_UUID = "0000ff02-0000-1000-8000-00805f9b34fb"
    const val NOTIFY_UUID = "0000ff03-0000-1000-8000-00805f9b34fb"

    /** The Wi-Fi Direct passphrase MActive Pro sends; the glasses accept push-button pairing as well. */
    const val P2P_PASSWORD = "Aa123456"

    internal const val MAGIC = 0xBC
    internal const val HEADER_LENGTH = 4
    internal const val FRAME_OVERHEAD = HEADER_LENGTH + 1

    private const val CONTROL_READ = 1
    private const val CONTROL_WRITE = 2

    private const val COMMAND_DEVICE_INFO = 0x01
    private const val COMMAND_ASSISTANT = 0x03
    private const val COMMAND_BATTERY = 0x07
    private const val COMMAND_CAPTURE = 0x0B
    private const val COMMAND_MEDIA = 0x0C
    private const val COMMAND_CAMERA = 0x11

    private const val MEDIA_START_P2P = 0x02
    private const val MEDIA_URL = 0x04
    private const val MEDIA_END = 0x05
    private const val MEDIA_COUNT = 0x06
    private const val MEDIA_FILE_DOWNLOADED = 0x09
    private const val MEDIA_P2P_STATUS = 0x0A

    private const val ASSISTANT_STOP_LISTENING = 0x02
    private const val ASSISTANT_STOP_SPEAKING = 0x05

    private const val CAMERA_SET_TIME = 0x01
    private const val CAMERA_MODE = 0x03

    private const val P2P_NAME_PREFIX = "AiGlassLASS"
    private const val P2P_NAME_ADDRESS_DIGITS = 4
    private const val P2P_NAME_FIELD_LENGTH = 32
    private const val P2P_PASSWORD_FIELD_LENGTH = 33

    private const val MEDIA_COUNT_PAYLOAD_LENGTH = 13
    private const val MEDIA_URL_PATH_OFFSET = 9
    private const val BYTE_MASK = 0xFF

    /** The Wi-Fi Direct name the glasses advertise: "AiGlassLASS" plus the last four hex digits of the BLE address. */
    fun p2pName(bleAddress: String): String {
        val digits = bleAddress.filter { it.isLetterOrDigit() }.uppercase()

        return P2P_NAME_PREFIX + digits.takeLast(P2P_NAME_ADDRESS_DIGITS)
    }

    fun deviceInfoRequest(): ByteArray = frame(COMMAND_DEVICE_INFO, CONTROL_READ, byteArrayOf(0))

    fun mediaCountRequest(): ByteArray = mediaCommand(MEDIA_COUNT)

    fun p2pStatusRequest(): ByteArray = mediaCommand(MEDIA_P2P_STATUS)

    /** Tells the glasses the import is over, so they turn Wi-Fi off. */
    fun mediaEnd(): ByteArray = mediaCommand(MEDIA_END)

    /** Asks the glasses to start a Wi-Fi Direct group with this [name] and [password]. */
    fun startP2p(name: String, password: String): ByteArray {
        val payload = byteArrayOf(MEDIA_START_P2P.toByte()) +
            name.encodeToByteArray().copyOf(P2P_NAME_FIELD_LENGTH) +
            password.encodeToByteArray().copyOf(P2P_PASSWORD_FIELD_LENGTH)

        return frame(COMMAND_MEDIA, CONTROL_WRITE, payload)
    }

    /** Acknowledges one downloaded file; the glasses then remove it from their storage. */
    fun fileDownloaded(fileName: String): ByteArray {
        val payload = byteArrayOf(MEDIA_FILE_DOWNLOADED.toByte()) + fileName.encodeToByteArray()

        return frame(COMMAND_MEDIA, CONTROL_WRITE, payload)
    }

    fun capture(action: NjyCaptureAction): ByteArray =
        frame(COMMAND_CAPTURE, CONTROL_WRITE, byteArrayOf(action.code.toByte()))

    /**
     * Sets the glasses clock, which names the media files: [epochSeconds] in UTC and the local offset from UTC.
     * Without it the files are dated from 2020-01-01.
     */
    fun setTime(epochSeconds: Long, utcOffsetSeconds: Int): ByteArray {
        val payload = byteArrayOf(CAMERA_SET_TIME.toByte()) +
            littleEndianBytes(epochSeconds.toInt()) +
            littleEndianBytes(utcOffsetSeconds)

        return frame(COMMAND_CAMERA, CONTROL_WRITE, payload)
    }

    /**
     * Ends what the glasses started on their own when their button was pressed. MActive Pro sends both frames,
     * in this order, when it stops its assistant; what each one does on its own is not known.
     */
    fun assistantStop(): List<ByteArray> = listOf(ASSISTANT_STOP_LISTENING, ASSISTANT_STOP_SPEAKING).map { subCommand ->
        frame(COMMAND_ASSISTANT, CONTROL_WRITE, byteArrayOf(subCommand.toByte()))
    }

    /** The meaning of a decoded [frame], or null for the commands this app does not use. */
    fun parse(frame: NjyFrame): NjyMessage? {
        val payload = frame.payload

        if (payload.isEmpty()) return null

        return when (frame.command) {
            COMMAND_ASSISTANT -> NjyMessage.ButtonPressed(payload.unsigned(0))
            COMMAND_BATTERY -> NjyMessage.Battery(payload.unsigned(0))
            COMMAND_DEVICE_INFO -> NjyMessage.DeviceInfo(payload.unsigned(0), payload.zeroTerminatedText(1))
            COMMAND_MEDIA -> parseMedia(payload)
            COMMAND_CAMERA -> parseCamera(payload)
            else -> null
        }
    }

    internal fun checksum(payload: ByteArray): Int = payload.sumOf { it.toInt() and BYTE_MASK } and BYTE_MASK

    private fun parseMedia(payload: ByteArray): NjyMessage? = when (payload.unsigned(0)) {
        MEDIA_START_P2P -> payload.getOrNull(1)?.let { NjyMessage.P2pStarted(it.toInt() == 1) }
        MEDIA_URL -> parseMediaUrl(payload)
        MEDIA_COUNT -> parseMediaCount(payload)
        else -> null
    }

    private fun parseMediaCount(payload: ByteArray): NjyMessage? {
        if (payload.size < MEDIA_COUNT_PAYLOAD_LENGTH) return null

        return NjyMessage.MediaCount(
            photos = payload.littleEndianInt(1),
            videos = payload.littleEndianInt(5),
            audios = payload.littleEndianInt(9),
        )
    }

    private fun parseMediaUrl(payload: ByteArray): NjyMessage? {
        if (payload.size <= MEDIA_URL_PATH_OFFSET) return null

        val host = (1..4).joinToString(".") { payload.unsigned(it).toString() }
        val port = payload.unsigned(5) or (payload.unsigned(6) shl 8)
        val path = payload.zeroTerminatedText(MEDIA_URL_PATH_OFFSET)

        return NjyMessage.MediaUrl("http://$host:$port$path")
    }

    private fun parseCamera(payload: ByteArray): NjyMessage? {
        if (payload.unsigned(0) != CAMERA_MODE || payload.size < 2) return null

        return NjyMessage.CameraMode(payload.unsigned(1))
    }

    private fun mediaCommand(subCommand: Int): ByteArray =
        frame(COMMAND_MEDIA, CONTROL_WRITE, byteArrayOf(subCommand.toByte()))

    private fun frame(command: Int, control: Int, payload: ByteArray): ByteArray =
        byteArrayOf(MAGIC.toByte(), command.toByte(), control.toByte(), payload.size.toByte()) +
            payload +
            checksum(payload).toByte()

    private fun littleEndianBytes(value: Int): ByteArray = ByteArray(Int.SIZE_BYTES) { (value ushr (8 * it)).toByte() }

    private fun ByteArray.unsigned(index: Int): Int = this[index].toInt() and BYTE_MASK

    private fun ByteArray.littleEndianInt(offset: Int): Int =
        (0..3).fold(0) { value, index -> value or (unsigned(offset + index) shl (8 * index)) }

    private fun ByteArray.zeroTerminatedText(offset: Int): String {
        val end = (offset until size).firstOrNull { this[it].toInt() == 0 } ?: size

        return decodeToString(offset, end)
    }
}

/** What the phone can ask the glasses' camera and recorder to do. */
enum class NjyCaptureAction(val code: Int) {
    PHOTO(0x09),
    VIDEO_START(0x0A),
    VIDEO_STOP(0x0B),
    AUDIO_START(0x0D),
    AUDIO_STOP(0x0E),
}

class NjyFrame(val command: Int, val control: Int, val payload: ByteArray)

sealed interface NjyMessage {
    data class Battery(val percent: Int) : NjyMessage

    data class DeviceInfo(val batteryPercent: Int, val firmware: String) : NjyMessage

    data class MediaCount(val photos: Int, val videos: Int, val audios: Int) : NjyMessage

    data class P2pStarted(val success: Boolean) : NjyMessage

    /** Where the glasses serve their media once the phone has joined their Wi-Fi Direct group. */
    data class MediaUrl(val url: String) : NjyMessage

    /** 0 idle, 2 photo, 3 video, 4 media transfer, 8 audio recording. */
    data class CameraMode(val mode: Int) : NjyMessage

    /** A button of the glasses was pressed; [button] 1 is the one that calls the assistant. */
    data class ButtonPressed(val button: Int) : NjyMessage {
        val callsAssistant: Boolean get() = button == ASSISTANT_BUTTON

        private companion object {
            const val ASSISTANT_BUTTON = 1
        }
    }
}

/** Reassembles frames from BLE notifications, which may split one frame or carry several. */
class NjyFrameDecoder {
    private var buffer = ByteArray(0)

    fun append(chunk: ByteArray): List<NjyFrame> {
        buffer += chunk

        val frames = mutableListOf<NjyFrame>()

        while (true) {
            dropUntilMagic()

            if (buffer.size < NjyProtocol.FRAME_OVERHEAD) break

            val frameLength = (buffer[PAYLOAD_LENGTH_INDEX].toInt() and 0xFF) + NjyProtocol.FRAME_OVERHEAD

            if (buffer.size < frameLength) break

            val payload = buffer.copyOfRange(NjyProtocol.HEADER_LENGTH, frameLength - 1)
            val checksumMatches = NjyProtocol.checksum(payload) == (buffer[frameLength - 1].toInt() and 0xFF)

            if (!checksumMatches) {
                // Not a real frame start: skip this magic byte and look for the next one.
                buffer = buffer.copyOfRange(1, buffer.size)
                continue
            }

            frames += NjyFrame(buffer[COMMAND_INDEX].toInt() and 0xFF, buffer[CONTROL_INDEX].toInt() and 0xFF, payload)
            buffer = buffer.copyOfRange(frameLength, buffer.size)
        }

        return frames
    }

    private fun dropUntilMagic() {
        val start = buffer.indexOfFirst { (it.toInt() and 0xFF) == NjyProtocol.MAGIC }

        buffer = if (start < 0) ByteArray(0) else buffer.copyOfRange(start, buffer.size)
    }

    private companion object {
        const val COMMAND_INDEX = 1
        const val CONTROL_INDEX = 2
        const val PAYLOAD_LENGTH_INDEX = 3
    }
}
