package com.fersaiyan.cyanbridge.shared.devices.moyoung

/** One message of the MoYoung glasses' command channel (service FEA8: FE10 notifies, FE11 is written). */
class MoyoungPacket(val group: Int, val command: Int, val payload: ByteArray = ByteArray(0)) {
    fun encode(): ByteArray = byteArrayOf(
        MAGIC_0, MAGIC_1, payload.size.toByte(), (payload.size shr 8).toByte(), group.toByte(), command.toByte(),
    ) + payload

    fun isFor(other: MoyoungPacket) = group == other.group && command == other.command

    /** The glasses' answer to a command without an answer of its own: empty when they took it, else an error code and text. */
    val isResult: Boolean get() = group == RESULT_GROUP && command == 0

    companion object {
        internal const val MAGIC_0 = 0x4D.toByte()
        internal const val MAGIC_1 = 0x59.toByte()
        internal const val HEADER = 6
        private const val RESULT_GROUP = -1
    }
}

/** Puts the packets back together from the notifications they arrive in. */
class MoyoungPacketAssembler {
    private var buffer = ByteArray(0)

    fun add(chunk: ByteArray): List<MoyoungPacket> {
        // A packet always starts its own notification, so a new start ends one that lost its rest.
        buffer = if (buffer.isEmpty() || (startsPacket(chunk) && missing(buffer) != chunk.size)) chunk else buffer + chunk
        val packets = mutableListOf<MoyoungPacket>()
        while (buffer.isNotEmpty()) {
            if (!startsPacket(buffer)) {
                buffer = ByteArray(0)
                break
            }
            val size = MoyoungPacket.HEADER + payloadSize(buffer)
            if (buffer.size < size) break
            packets += MoyoungPacket(buffer[4].toInt(), buffer[5].toInt() and 0xFF, buffer.copyOfRange(MoyoungPacket.HEADER, size))
            buffer = buffer.copyOfRange(size, buffer.size)
        }
        return packets
    }

    fun reset() {
        buffer = ByteArray(0)
    }

    private fun startsPacket(bytes: ByteArray) =
        bytes.size >= MoyoungPacket.HEADER && bytes[0] == MoyoungPacket.MAGIC_0 && bytes[1] == MoyoungPacket.MAGIC_1

    private fun payloadSize(bytes: ByteArray) = (bytes[2].toInt() and 0xFF) or ((bytes[3].toInt() and 0xFF) shl 8)

    private fun missing(bytes: ByteArray) = MoyoungPacket.HEADER + payloadSize(bytes) - bytes.size
}
