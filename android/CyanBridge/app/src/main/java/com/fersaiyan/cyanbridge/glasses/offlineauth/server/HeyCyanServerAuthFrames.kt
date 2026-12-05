package com.fersaiyan.cyanbridge.glasses.offlineauth.server

import com.fersaiyan.cyanbridge.glasses.offlineauth.HeyCyanAuthProtocol

/**
 * Builders and parsers for the HeyCyan device-auth command (cmd 0x72) that opens the firmware command
 * gate on current A02S/M02S builds.
 *
 * Background (interoperability on the owner's own glasses, vendor-authorized): on these builds the
 * glasses answer the gated Wi-Fi-start / heartbeat commands with a 1-byte NAK until an on-device gate
 * flag is set. That flag is set only by this command, and only after the firmware verifies a
 * **server-produced RSA signature** over a device-rebuilt message (its own MAC + the validity window).
 * CyanBridge obtains that signature from HeyCyan's own signing server (see [HeyCyanServerAuthClient])
 * and relays it here. No key is held or forged on the phone; the phone only carries the server's
 * signature to the glasses.
 *
 * This corrects the earlier [HeyCyanAuthProtocol.CMD_PARAM_STORE_DEAD_END] note: on these builds
 * cmd 0x72 is the device-auth handler, not a dead-end parameter store.
 *
 * Pure Kotlin (no Android, no vendor AAR) so it is JVM-unit-testable and drivable by both the real
 * transport and the simulated glasses.
 *
 * Inner payload shapes (little-endian throughout):
 * ```
 *   challenge request : [ 0x01, 0x01 ]                                   (no length, no data)
 *   offline-ticket    : [ 0x02, 0x02, dataLenLo, dataLenHi, data ]       data = issued[4]+expires[4]+sig[256]
 *   online-auth       : [ 0x02, 0x01, dataLenLo, dataLenHi, data ]       data = expires[4]+sig[256]
 * ```
 * The whole inner payload is wrapped by [HeyCyanAuthProtocol.bcFrame] under opcode 0x72, which adds
 * the 0xBC header, the outer length and the CRC-16/MODBUS the firmware verifies first. CyanBridge uses
 * the offline-ticket path (longer, cacheable window).
 *
 * Window values are **device-epoch seconds** (Unix seconds minus [DEVICE_EPOCH_OFFSET_SECONDS]); the
 * firmware's clock is device-epoch. Tickets are kept in Unix seconds and converted here, in one place.
 */
object HeyCyanServerAuthFrames {

    /** cmd 114 / 0x72: device-auth (server-signed RSA token). */
    const val CMD_DEVICE_AUTH = 0x72

    /** Write-frame leading byte (both ticket and online modes). */
    const val SUBOP_WRITE = 0x02

    /** Challenge-request leading byte. */
    const val SUBOP_CHALLENGE = 0x01

    /** Write mode 2: present the offline ticket (issued + expires + signature). CyanBridge's path. */
    const val MODE_WRITE_TICKET = 2

    /** Write mode 1: present a short online auth token (expires + signature). */
    const val MODE_WRITE_ONLINE = 1

    /** The server signature is RSA-2048, i.e. exactly 256 bytes. */
    const val SIGNATURE_LEN = 256

    /** Device-epoch base: seconds between the Unix epoch and the firmware's epoch (2000-01-01, UTC+8). */
    const val DEVICE_EPOCH_OFFSET_SECONDS = 946_656_000L

    /** data = issued(4) + expires(4) + signature(256). */
    const val TICKET_DATA_LEN = 4 + 4 + SIGNATURE_LEN

    /** Reply payload `[0x02, 0x01]` = verify OK, gate flag set. */
    val REPLY_OK: ByteArray = byteArrayOf(SUBOP_WRITE.toByte(), 0x01)

    /** Reply payload `[0x02, 0x00]` = verify failed, gate flag unchanged. */
    val REPLY_FAIL: ByteArray = byteArrayOf(SUBOP_WRITE.toByte(), 0x00)

    /** Wraps an inner payload into the full on-wire 0xBC frame for cmd 0x72. */
    private fun frame(inner: ByteArray): ByteArray = HeyCyanAuthProtocol.bcFrame(CMD_DEVICE_AUTH, inner)

    private fun writeHeader(mode: Int, dataLen: Int): ByteArray = byteArrayOf(
        SUBOP_WRITE.toByte(),
        mode.toByte(),
        (dataLen and 0xFF).toByte(),
        ((dataLen ushr 8) and 0xFF).toByte(),
    )

    /** Convert Unix epoch seconds to the firmware's device-epoch seconds. */
    fun toDeviceEpoch(unixSeconds: Long): Long = unixSeconds - DEVICE_EPOCH_OFFSET_SECONDS

    /** Convert device-epoch seconds back to Unix epoch seconds. */
    fun fromDeviceEpoch(deviceSeconds: Long): Long = deviceSeconds + DEVICE_EPOCH_OFFSET_SECONDS

    /** Little-endian 32-bit encode of an epoch-seconds window bound (matches the app's window encoder). */
    fun le32(value: Long): ByteArray = byteArrayOf(
        (value and 0xFF).toByte(),
        ((value ushr 8) and 0xFF).toByte(),
        ((value ushr 16) and 0xFF).toByte(),
        ((value ushr 24) and 0xFF).toByte(),
    )

    /** Little-endian 32-bit decode (inverse of [le32]); reads 4 bytes from [offset]. */
    fun readLe32(bytes: ByteArray, offset: Int): Long {
        require(offset + 4 <= bytes.size) { "need 4 bytes at offset $offset" }
        return ((bytes[offset].toLong() and 0xFF)) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFF) shl 24)
    }

    /** Challenge-request frame: inner `01 01`, wrapped under cmd 0x72. */
    fun challengeRequestFrame(): ByteArray = frame(byteArrayOf(SUBOP_CHALLENGE.toByte(), 0x01))

    /**
     * Offline-ticket frame: present [issuedUnix]/[expiresUnix] (Unix seconds) and the 256-byte server
     * [signature]. Window values are converted to device-epoch for the wire. The glasses rebuild their
     * own message from their MAC + these (device-epoch) bounds and RSA-verify [signature].
     */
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

    /**
     * The device-rebuilt message the firmware verifies: `"GSAT" + mac[6] + start[4 LE] + end[4 LE]`,
     * where start/end are **device-epoch** seconds (the raw LE32 values carried in the frame). The
     * signing server signs this exact byte string.
     */
    fun signedMessage(mac: ByteArray, startDeviceEpoch: Long, endDeviceEpoch: Long, magic: String = "GSAT"): ByteArray {
        require(mac.size == 6) { "mac must be 6 bytes, got ${mac.size}" }
        return magic.toByteArray(Charsets.US_ASCII) + mac + le32(startDeviceEpoch) + le32(endDeviceEpoch)
    }

    /** True when a reply payload signals verify success (`[0x02, 0x01]`). */
    fun isAuthAccepted(replyPayload: ByteArray): Boolean =
        replyPayload.size >= 2 &&
            (replyPayload[0].toInt() and 0xFF) == SUBOP_WRITE &&
            (replyPayload[1].toInt() and 0xFF) == 0x01

    /**
     * Extracts the 16 challenge bytes from a challenge-request reply, or null when the glasses refused or
     * the reply has another layout. The caller lowercase-hex-encodes them into the server request's
     * `challenge` field.
     */
    fun challengeFromReply(replyPayload: ByteArray): ByteArray? {
        // Reply layout (same parse as the vendor SDK): 01 | status | len LE16 | challenge[len]. Status 0 means
        // the glasses refused to issue a challenge. Only a 16-byte challenge is accepted; the length field is
        // not part of the challenge the server expects.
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
