package com.fersaiyan.cyanbridge.shared.glasses

import com.fersaiyan.cyanbridge.glasses.offlineauth.HeyCyanAuthProtocol

/**
 * The reply of a glasses command (0x41), read from the raw frame. Replies start `02 <dataType> <work type>`; a
 * camera or Wi-Fi command (dataType 1) goes on with `<error code> <current work>`, where error code 1 is accepted.
 */
data class HeyCyanControlReply(val dataType: Int, val workType: Int, val errorCode: Int?, val currentWork: Int?) {
    companion object {
        const val WORK_MODE = 1
        const val TRANSFER = 0x04
        const val UPDATE = 0x05
        const val LIVE_START = 0x14
        const val LIVE_STOP = 0x15

        /** The glasses' low battery reply: it stands in the place of the work type, and the command was not carried out. */
        const val LOW_BATTERY = 0x8A

        /** [workType] may be the signed byte of the vendor SDK. */
        fun isLowBattery(dataType: Int, workType: Int): Boolean = dataType == WORK_MODE && (workType and 0xFF) == LOW_BATTERY

        /** Null for a refusal, the empty frame, and anything too short to be a reply. */
        fun parse(opcode: Int, payload: ByteArray): HeyCyanControlReply? {
            if (opcode != HeyCyanAuthProtocol.CMD_CAMERA || payload.size < 3) return null
            fun at(index: Int) = payload.getOrNull(index)?.toInt()?.and(0xFF)
            return HeyCyanControlReply(at(1)!!, at(2)!!, at(3), at(4))
        }

        /**
         * The hotspot the glasses announce after a live-video start, in the layout of the transfer announcement
         * ([AqcHotspotProtocol.parseHotspotAnnouncement]) with their own work type.
         */
        fun liveHotspot(opcode: Int, payload: ByteArray): AqcHotspotProtocol.HotspotCredentials? = hotspotOf(LIVE_START, opcode, payload)

        /** As [liveHotspot], after the update-mode command. */
        fun updateHotspot(opcode: Int, payload: ByteArray): AqcHotspotProtocol.HotspotCredentials? = hotspotOf(UPDATE, opcode, payload)

        private fun hotspotOf(workType: Int, opcode: Int, payload: ByteArray): AqcHotspotProtocol.HotspotCredentials? {
            if (opcode != HeyCyanAuthProtocol.CMD_CAMERA || payload.getOrNull(2)?.toInt() != workType) return null
            return AqcHotspotProtocol.parseHotspotAnnouncement(payload.copyOf().also { it[2] = TRANSFER.toByte() })
        }
    }
}

/**
 * Collects the answer to one mode command ([workType]): its reply, a refusal, or nothing. Only dataType 1 counts, so
 * media counts and empty frames that share the opcode do not hide the real reply.
 */
class HeyCyanCommandWatch(private val workType: Int) {
    var reply: HeyCyanControlReply? = null
        private set
    var refused: Boolean = false
        private set

    /** The low battery reply to a live video start, which would otherwise look like silence. */
    var lowBattery: Boolean = false
        private set

    val answered: Boolean get() = reply != null || refused || lowBattery

    fun onFrame(opcode: Int, payload: ByteArray) {
        if (HeyCyanAuthProtocol.refusedCommand(opcode, payload) == HeyCyanAuthProtocol.CMD_CAMERA) refused = true
        val parsed = HeyCyanControlReply.parse(opcode, payload) ?: return
        if (workType == HeyCyanControlReply.LIVE_START && HeyCyanControlReply.isLowBattery(parsed.dataType, parsed.workType)) lowBattery = true
        if (parsed.dataType == HeyCyanControlReply.WORK_MODE && parsed.workType == workType && reply == null) reply = parsed
    }

    val transferReply: TransferReply
        get() = HeyCyanSyncChecks.transferReply(reply?.dataType, reply?.errorCode, refused)

    val busyWork: GlassesBusyWork?
        get() = reply?.let { HeyCyanSyncChecks.busyWork(it.dataType, it.errorCode ?: return null, it.currentWork ?: return null) }

    fun describe(): String = reply?.let { "error=${it.errorCode},work=${it.currentWork}" } ?: if (refused) "refused" else if (lowBattery) "low battery" else "no reply"
}

/** Glasses commands both apps send as raw bytes. */
object HeyCyanCommands {
    /** Live video over Wi-Fi Direct (Android) or over the glasses' own hotspot (iPhone). */
    val LIVE_START_WIFI_DIRECT: ByteArray = byteArrayOf(0x02, 0x01, 0x14, 0x01)
    val LIVE_START_HOTSPOT: ByteArray = byteArrayOf(0x02, 0x01, 0x14, 0x02)
    val LIVE_STOP: ByteArray = byteArrayOf(0x02, 0x01, 0x15, 0x01)
    val WIFI_IP: ByteArray = byteArrayOf(0x02, 0x03)

    /** Heartbeat payload for [mode] (4: Wi-Fi modes such as live video), sent as command 0x45. */
    fun heartbeat(mode: Int): ByteArray = byteArrayOf(mode.toByte(), 0x01)

    const val LIVE_HEARTBEAT_MODE = 4
    const val LIVE_HEARTBEAT_INTERVAL_MS = 5_000L

    /** The recorder limits the app sets on every connection: the longest the glasses take. */
    const val MAX_VIDEO_SECONDS = 720
    const val MAX_AUDIO_SECONDS = 7_200

    /** Stream addresses of the glasses, most likely [ips] first: the vendor app's path, then other camera firmware's. */
    fun liveUrls(ips: List<String>): List<String> =
        ips.distinct().take(MAX_LIVE_ADDRESSES).flatMap { listOf("rtsp://$it:8554/ch0", "rtsp://$it:554/testH264VideoStreamer") }

    /** Every wrong address costs the player a time-out. */
    private const val MAX_LIVE_ADDRESSES = 2
}

/**
 * One serial frame cut into the pieces that fit one Bluetooth write. The glasses join them again by the length in the
 * frame's header, so the pieces must follow each other without another frame between them.
 */
fun splitForBluetooth(frame: ByteArray, maxWrite: Int): List<ByteArray> {
    require(maxWrite > 0) { "maxWrite must be positive" }
    return (frame.indices step maxWrite).map { frame.copyOfRange(it, minOf(it + maxWrite, frame.size)) }
}
