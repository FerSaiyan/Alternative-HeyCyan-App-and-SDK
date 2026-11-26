package com.fersaiyan.cyanbridge.glasses.offlineauth.server

import com.fersaiyan.cyanbridge.glasses.offlineauth.HeyCyanAuthProtocol

 






























object HeyCyanServerAuthFrames {

     
    const val CMD_DEVICE_AUTH = 0x72

     
    const val SUBOP_WRITE = 0x02

     
    const val SUBOP_CHALLENGE = 0x01

     
    const val MODE_WRITE_TICKET = 2

     
    const val MODE_WRITE_ONLINE = 1

     
    const val SIGNATURE_LEN = 256

     
    const val DEVICE_EPOCH_OFFSET_SECONDS = 946_656_000L

     
    const val TICKET_DATA_LEN = 4 + 4 + SIGNATURE_LEN

     
    val REPLY_OK: ByteArray = byteArrayOf(SUBOP_WRITE.toByte(), 0x01)

     
    val REPLY_FAIL: ByteArray = byteArrayOf(SUBOP_WRITE.toByte(), 0x00)

     
    private fun frame(inner: ByteArray): ByteArray = HeyCyanAuthProtocol.bcFrame(CMD_DEVICE_AUTH, inner)

    private fun writeHeader(mode: Int, dataLen: Int): ByteArray = byteArrayOf(
        SUBOP_WRITE.toByte(),
        mode.toByte(),
        (dataLen and 0xFF).toByte(),
        ((dataLen ushr 8) and 0xFF).toByte(),
    )

     
    fun toDeviceEpoch(unixSeconds: Long): Long = unixSeconds - DEVICE_EPOCH_OFFSET_SECONDS

     
    fun fromDeviceEpoch(deviceSeconds: Long): Long = deviceSeconds + DEVICE_EPOCH_OFFSET_SECONDS

     
    fun le32(value: Long): ByteArray = byteArrayOf(
        (value and 0xFF).toByte(),
        ((value ushr 8) and 0xFF).toByte(),
        ((value ushr 16) and 0xFF).toByte(),
        ((value ushr 24) and 0xFF).toByte(),
    )

     
    fun readLe32(bytes: ByteArray, offset: Int): Long {
        require(offset + 4 <= bytes.size) { "need 4 bytes at offset $offset" }
        return ((bytes[offset].toLong() and 0xFF)) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFF) shl 24)
    }

     
    fun challengeRequestFrame(): ByteArray = frame(byteArrayOf(SUBOP_CHALLENGE.toByte(), 0x01))

     




    fun serverSignatureFrame(issuedUnix: Long, expiresUnix: Long, signature: ByteArray): ByteArray {
        require(signature.size == SIGNATURE_LEN) {
            "server signature must be $SIGNATURE_LEN bytes, got ${signature.size}"
        }
        val data = ByteArray(TICKET_DATA_LEN)
        le32(toDeviceEpoch(issuedUnix)).copyInto(data, 0)
        le32(toDeviceEpoch(expiresUnix)).copyInto(data, 4)
        signature.copyInto(data, 8)
        return frame(writeHeader(MODE_WRITE_TICKET, data.size) + data)
    }

     




    fun signedMessage(mac: ByteArray, startDeviceEpoch: Long, endDeviceEpoch: Long, magic: String = "GSAT"): ByteArray {
        require(mac.size == 6) { "mac must be 6 bytes, got ${mac.size}" }
        return magic.toByteArray(Charsets.US_ASCII) + mac + le32(startDeviceEpoch) + le32(endDeviceEpoch)
    }

     
    fun isAuthAccepted(replyPayload: ByteArray): Boolean =
        replyPayload.size >= 2 &&
            (replyPayload[0].toInt() and 0xFF) == SUBOP_WRITE &&
            (replyPayload[1].toInt() and 0xFF) == 0x01

     




    fun challengeFromReply(replyPayload: ByteArray): ByteArray? {
         
         
         
        if (replyPayload.size < CHALLENGE_HEADER_LEN + CHALLENGE_LEN) return null
        if ((replyPayload[0].toInt() and 0xFF) != SUBOP_CHALLENGE) return null
        if ((replyPayload[1].toInt() and 0xFF) == 0) return null
        val len = (replyPayload[2].toInt() and 0xFF) or ((replyPayload[3].toInt() and 0xFF) shl 8)
        if (len != CHALLENGE_LEN) return null
        return replyPayload.copyOfRange(CHALLENGE_HEADER_LEN, CHALLENGE_HEADER_LEN + CHALLENGE_LEN)
    }

    private const val CHALLENGE_HEADER_LEN = 4
    const val CHALLENGE_LEN = 16
}
