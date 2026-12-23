package com.fersaiyan.cyanbridge.glasses.offlineauth

/**
 * HeyCyan (JieLi/Oudmon) native **offline** auth protocol: transport codec, opcodes, and frame codecs.
 *
 * This restores the device owner's own access to their own glasses through the device's own
 * **symmetric** handshake (the public SDK-default link key). It is NOT the HeyCyan cloud auth path
 * (server token). On this legacy path cmd-114 (0x72) is treated as a parameter store, not the auth
 * step; the server-signed-token path lives separately in `server/HeyCyanServerAuthFrames`.
 *
 * All pure Kotlin (no platform code, no vendor SDK) so it is unit-testable and drivable by both the
 * real [GlassesAuthTransport] and the simulated glasses.
 */
object HeyCyanAuthProtocol {

    // ---- Oudmon 0xBC command transport --------------------------------------------------------
    // Framing: BC | opcode(1) | len(2 LE) | CRC16-MODBUS-of-payload(2 LE) | payload
    // Empty payload => len 00 00, CRC field FF FF.

    const val BC_HEADER = 0xBC

    /** cmd-71 / 0x47: capability probe. Reply payload byte 8 carries the auth capability bitfield. */
    const val CMD_CAPABILITY = 0x47

    /**
     * cmd-64 / 0x40: set the glasses' clock. Payload = the vendor SDK's 9-byte time record (BCD date and
     * time in the phone's zone, language, zone offset). The glasses check a server ticket's time window
     * against this clock, so it is sent before a ticket is presented.
     */
    const val CMD_CLOCK = 0x40

    /** cmd-113 / 0x71: user-bind control (status / front-button bind / unbind). */
    const val CMD_BIND = 0x71

    /** Camera control opcode. Photo = {02,01,01}; video-start = {02,01,02}. */
    const val CMD_CAMERA = 0x41

    /**
     * cmd-114 / 0x72. On this legacy symmetric path it is not the auth step; the server-signed-token
     * device-auth lives in `server/HeyCyanServerAuthFrames`. Kept as a named constant for clarity.
     */
    const val CMD_PARAM_STORE_DEAD_END = 0x72

    // ---- cmd-47 capability reply (payload byte 8) ----------------------------------------------
    // Current units reply with a 16-byte payload; the bitfield is payload[8] (byte 14 of the whole
    // frame, counting the 6-byte BC header). payload[14] is always 0 on real units, so reading it
    // made every gated unit look like it needed no unlock.

    const val CAPABILITY_BYTE_INDEX = 8
    const val LAYOUT_BYTE_INDEX = 1
    const val CAP_DEVICE_AUTH_REQUIRED = 0x40
    const val CAP_BIND_REQUIRED = 0x10
    const val CAP_PRESENT = 0x80

    /** M02S/A02S post-auth units report 0xD0 = present(0x80) | device-auth(0x40) | bind(0x10). */
    const val CAP_M02S_BOTH_REQUIRED = 0xD0

    // ---- cmd-71 bind modes & status (reply status at payload offset 1) ------------------------

    const val BIND_MODE_STATUS = 3
    const val BIND_MODE_BIND = 2
    const val BIND_MODE_UNBIND = 4
    const val BIND_BUTTON_WINDOW_MS = 20_000L

    // 0x71 mode-3 status reply byte (payload[1]) as the firmware actually returns it: UNBOUND=2,
    // BOUND_SELF=1, BOUND_OTHER=0. An earlier assumed 0/1/2 mapping had UNBOUND/OTHER swapped, which
    // misread a brand-new (unbound) unit as "bound to another account". Re-verify on a physical unit.
    const val BIND_STATUS_UNBOUND = 2
    const val BIND_STATUS_BOUND_SELF = 1
    const val BIND_STATUS_BOUND_OTHER = 0

    const val BIND_RESULT_OK = 1
    const val BIND_RESULT_REJECTED = 0

    // ---- cmd-71 on server-ticket units (current A02S/M02S builds) -------------------------------
    // These units answer cmd 0x71 only after the server ticket has been accepted (before that it gets
    // the 1-byte 03 refusal like the other gated commands). Their status query (mode 3) reply is
    // [0x03, status] with: 1 = this controller id is the registered one (link ready), 2 = nothing is
    // registered yet (a front-button bind is needed), 0 = a different controller id is registered.
    // A bind request (mode 2) gets no immediate reply: the unit answers [0x02, record...] when the front
    // button is pressed (record = [idLen, id...]) or [0x02, 0...] when the ~20 s window runs out.

    const val SERVER_BIND_LINKED = 1
    const val SERVER_BIND_UNREGISTERED = 2
    const val SERVER_BIND_OTHER_CONTROLLER = 0

    /** True when a server-unit bind-request reply carries a registration record (front button pressed). */
    fun serverBindPressed(payload: ByteArray): Boolean =
        payload.size >= 2 && (payload[0].toInt() and 0xFF) == BIND_MODE_BIND && (payload[1].toInt() and 0xFF) != 0

    /** Default controller id used for bind when the app has not assigned one. */
    val DEFAULT_USER_ID: ByteArray = byteArrayOf(0x01)

    // ---- JieLi RCSP device-auth (FE DC BA channel, NOT 0xBC) ----------------------------------
    // Stock jl_bt_ota RcspAuth with the SDK-default link key.

    val RCSP_HEADER: ByteArray = byteArrayOf(0xFE.toByte(), 0xDC.toByte(), 0xBA.toByte())

    /**
     * Reset-auth command (stock RcspAuth): FE DC BA C0 06 00 02 00 01 EF.
     * Triggers the device to issue its challenge.
     */
    val RCSP_RESET_AUTH: ByteArray = byteArrayOf(
        0xFE.toByte(), 0xDC.toByte(), 0xBA.toByte(), 0xC0.toByte(),
        0x06, 0x00, 0x02, 0x00, 0x01, 0xEF.toByte(),
    )

    /** 17-byte nonce frame type: challenge (device -> phone). */
    const val RCSP_TYPE_CHALLENGE = 0x00

    /** 17-byte nonce frame type: response (phone -> device). */
    const val RCSP_TYPE_RESPONSE = 0x01

    /** Device auth-ok marker (first byte of the 5-byte ok reply {0x02,...}). */
    const val RCSP_AUTH_OK = 0x02

    const val CHALLENGE_LEN = 16

    /**
     * SDK-default JieLi link key (public).
     * 06 77 5f 87 91 8d d4 23 00 5d f1 d8 cf 0c 14 2b
     */
    val DEFAULT_LINK_KEY: ByteArray = byteArrayOf(
        0x06, 0x77, 0x5f.toByte(), 0x87.toByte(), 0x91.toByte(), 0x8d.toByte(), 0xd4.toByte(), 0x23,
        0x00, 0x5d, 0xf1.toByte(), 0xd8.toByte(), 0xcf.toByte(), 0x0c, 0x14, 0x2b,
    )

    // ---- CRC-16/MODBUS (poly 0xA001, init 0xFFFF, reflected) ----------------------------------

    fun crc16Modbus(payload: ByteArray): Int {
        var crc = 0xFFFF
        for (b in payload) {
            crc = crc xor (b.toInt() and 0xFF)
            repeat(8) {
                crc = if (crc and 0x0001 != 0) (crc ushr 1) xor 0xA001 else crc ushr 1
            }
        }
        return crc and 0xFFFF
    }

    // ---- 0xBC frame codec --------------------------------------------------------------------

    /** Wraps [payload] under opcode into the full on-wire 0xBC frame: BC|op|lenLo|lenHi|crcLo|crcHi|payload. */
    fun bcFrame(opcode: Int, payload: ByteArray): ByteArray {
        val len = payload.size
        val crc = if (payload.isEmpty()) 0xFFFF else crc16Modbus(payload)
        val frame = ByteArray(6 + len)
        frame[0] = BC_HEADER.toByte()
        frame[1] = opcode.toByte()
        frame[2] = (len and 0xFF).toByte()
        frame[3] = ((len ushr 8) and 0xFF).toByte()
        frame[4] = (crc and 0xFF).toByte()
        frame[5] = ((crc ushr 8) and 0xFF).toByte()
        payload.copyInto(frame, 6)
        return frame
    }

    /** A decoded 0xBC frame. */
    data class BcFrame(val opcode: Int, val payload: ByteArray) {
        override fun equals(other: Any?): Boolean =
            this === other || (other is BcFrame && opcode == other.opcode && payload.contentEquals(other.payload))

        override fun hashCode(): Int = 31 * opcode + payload.contentHashCode()
    }

    /** Parses and CRC-verifies an on-wire 0xBC frame, or returns null if malformed/bad CRC. */
    fun parseBcFrame(frame: ByteArray): BcFrame? {
        if (frame.size < 6 || frame[0].toInt() and 0xFF != BC_HEADER) return null
        val opcode = frame[1].toInt() and 0xFF
        val len = (frame[2].toInt() and 0xFF) or ((frame[3].toInt() and 0xFF) shl 8)
        if (frame.size != 6 + len) return null
        val crc = (frame[4].toInt() and 0xFF) or ((frame[5].toInt() and 0xFF) shl 8)
        val payload = frame.copyOfRange(6, 6 + len)
        val expected = if (payload.isEmpty()) 0xFFFF else crc16Modbus(payload)
        if (crc != expected) return null
        return BcFrame(opcode, payload)
    }

    // ---- Command frame builders --------------------------------------------------------------

    /** Clock set: BC 40 <len> <crc> <vendor time record>. */
    fun clockFrame(timeRecord: ByteArray): ByteArray = bcFrame(CMD_CLOCK, timeRecord)

    /** Length of the vendor time record: 6 BCD date/time bytes, language, zone byte, trailing 1. */
    const val CLOCK_RECORD_LEN = 9

    /**
     * Rewrites a vendor time record ([base], whose language byte is kept) to show the wall-clock time of
     * [nowMillis] in the zone [offsetMinutes] east of UTC. The glasses store the BCD wall time as-is and do not apply the zone byte, so
     * the zone the record is written in decides what time the glasses believe it is. Mirrors the vendor
     * encoding: one second ahead, year modulo 2000, zone byte = ((24 + offsetHours) % 24) * 2 + 1.
     */
    fun clockRecordInZone(base: ByteArray, nowMillis: Long, offsetMinutes: Int): ByteArray {
        val wallSeconds = (nowMillis + 1_000L + offsetMinutes * 60_000L).floorDiv(1_000L)
        val secondOfDay = wallSeconds.mod(86_400L).toInt()
        val (year, month, day) = civilDate(wallSeconds.floorDiv(86_400L))
        fun bcd(v: Int): Byte = (((v / 10) shl 4) or (v % 10)).toByte()
        val out = base.copyOf(CLOCK_RECORD_LEN)
        out[0] = bcd(year % 2000)
        out[1] = bcd(month)
        out[2] = bcd(day)
        out[3] = bcd(secondOfDay / 3_600)
        out[4] = bcd(secondOfDay / 60 % 60)
        out[5] = bcd(secondOfDay % 60)
        out[7] = ((((24f + offsetMinutes / 60f) % 24f) * 2f) + 1f).toInt().toByte()
        out[8] = 0x01
        return out
    }

    /** Year, month (1-12) and day of the proleptic Gregorian calendar, [epochDay] days after 1970-01-01. */
    private fun civilDate(epochDay: Long): Triple<Int, Int, Int> {
        val shifted = epochDay + 719_468L
        val era = shifted.floorDiv(146_097L)
        val dayOfEra = shifted - era * 146_097L
        val yearOfEra = (dayOfEra - dayOfEra / 1_460 + dayOfEra / 36_524 - dayOfEra / 146_096) / 365
        val dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100)
        val shiftedMonth = (5 * dayOfYear + 2) / 153
        val day = (dayOfYear - (153 * shiftedMonth + 2) / 5 + 1).toInt()
        val month = (if (shiftedMonth < 10) shiftedMonth + 3 else shiftedMonth - 9).toInt()
        val year = (yearOfEra + era * 400 + if (month <= 2) 1 else 0).toInt()
        return Triple(year, month, day)
    }

    /** Server tickets carry their window in UTC+8 wall time, so the glasses' clock must match it. */
    const val TICKET_CLOCK_OFFSET_MINUTES = 8 * 60

    /** The language byte of a time record made without the vendor SDK (its table: 1 = English). */
    const val CLOCK_LANGUAGE_ENGLISH = 1

    /** A whole time record for a platform whose vendor SDK does not expose one. */
    fun clockRecord(nowMillis: Long, offsetMinutes: Int, language: Int = CLOCK_LANGUAGE_ENGLISH): ByteArray =
        clockRecordInZone(ByteArray(CLOCK_RECORD_LEN).also { it[6] = language.toByte() }, nowMillis, offsetMinutes)

    /** Capability probe: BC 47 02 00 <crc> 01 00. */
    fun capabilityQueryFrame(): ByteArray = bcFrame(CMD_CAPABILITY, byteArrayOf(0x01, 0x00))

    /** Bind status query (mode 3): BC 71 ... 03 idLen <userId>. */
    fun bindStatusFrame(userId: ByteArray = DEFAULT_USER_ID): ByteArray =
        bcFrame(CMD_BIND, bindPayload(BIND_MODE_STATUS, userId))

    /** Bind request (mode 2, front-button): BC 71 ... 02 idLen <userId>. */
    fun bindRequestFrame(userId: ByteArray = DEFAULT_USER_ID): ByteArray =
        bcFrame(CMD_BIND, bindPayload(BIND_MODE_BIND, userId))

    /** Unbind (mode 4). */
    fun unbindFrame(userId: ByteArray = DEFAULT_USER_ID): ByteArray =
        bcFrame(CMD_BIND, bindPayload(BIND_MODE_UNBIND, userId))

    private fun bindPayload(mode: Int, userId: ByteArray): ByteArray =
        ByteArray(2 + userId.size).also {
            it[0] = mode.toByte()
            it[1] = userId.size.toByte()
            userId.copyInto(it, 2)
        }

    /** Photo capture: BC 41 03 00 <crc> 02 01 01. */
    fun photoFrame(): ByteArray = bcFrame(CMD_CAMERA, byteArrayOf(0x02, 0x01, 0x01))

    /** Video-start: BC 41 03 00 <crc> 02 01 02. */
    fun videoStartFrame(): ByteArray = bcFrame(CMD_CAMERA, byteArrayOf(0x02, 0x01, 0x02))

    // ---- RCSP device-auth frame builders (FE DC BA) ------------------------------------------

    /** Reset-auth: triggers the device to issue its challenge. */
    fun authResetFrame(): ByteArray = RCSP_RESET_AUTH.copyOf()

    /**
     * RCSP response frame: FE DC BA | [RCSP_TYPE_RESPONSE] | <16-byte response>. The inner nonce frame
     * is the "[type]+16data" form, carried on the FE DC BA channel. The exact FE DC BA sub-framing is
     * finalized here; the response derivation is stock RcspAuth with the default key (see
     * [HeyCyanSymmetricAuth]).
     */
    fun authResponseFrame(response: ByteArray): ByteArray {
        require(response.size == CHALLENGE_LEN) { "auth response must be $CHALLENGE_LEN bytes" }
        return ByteArray(RCSP_HEADER.size + 1 + CHALLENGE_LEN).also {
            RCSP_HEADER.copyInto(it, 0)
            it[RCSP_HEADER.size] = RCSP_TYPE_RESPONSE.toByte()
            response.copyInto(it, RCSP_HEADER.size + 1)
        }
    }

    // ---- Response parsers --------------------------------------------------------------------

    data class AuthRequirement(val deviceAuthRequired: Boolean, val bindRequired: Boolean) {
        val anyRequired: Boolean get() = deviceAuthRequired || bindRequired
    }

    fun parseCapability(capabilityByte: Int): AuthRequirement = AuthRequirement(
        deviceAuthRequired = capabilityByte and CAP_DEVICE_AUTH_REQUIRED != 0,
        bindRequired = capabilityByte and CAP_BIND_REQUIRED != 0,
    )

    /**
     * The control-layout id (payload byte 1 of a full cmd-47 reply): which buttons and touch gestures the
     * glasses have, used to pick their controls guide. Null for a short reply (a refusal or an older unit).
     */
    fun layoutIdOf(payload: ByteArray): Int? =
        if (payload.size > CAPABILITY_BYTE_INDEX) payload[LAYOUT_BYTE_INDEX].toInt() and 0xFF else null

    /** Pulls the capability bitfield (payload byte 8) out of a cmd-47 reply payload, or null when too short. */
    fun capabilityByteOf(payload: ByteArray): Int? =
        if (payload.size > CAPABILITY_BYTE_INDEX) payload[CAPABILITY_BYTE_INDEX].toInt() and 0xFF else null

    /** Bind/status reply: status byte at payload offset 1 ({sub-op, status}). */
    fun bindStatusOf(payload: ByteArray): Int? =
        if (payload.size > 1) payload[1].toInt() and 0xFF else null

    /** The one-byte reply of a gated command that glasses give while they are not activated. */
    const val REFUSAL_BYTE = 0x03

    /** The heartbeat of the glasses' camera, Wi-Fi and voice modes (payload `[mode, 01]`); gated like [CMD_CAMERA]. */
    const val CMD_HEARTBEAT = 0x45

    /**
     * The gated command that glasses refused with [frame] (`bc 41 01 00 ff 41 03`), or null. Only this exact frame is
     * a refusal: glasses can also send an empty 0x41 frame in the middle of a transfer that works.
     */
    fun refusedCommand(frame: ByteArray): Int? = parseBcFrame(frame)?.let { refusedCommand(it.opcode, it.payload) }

    fun refusedCommand(opcode: Int, payload: ByteArray): Int? = opcode.takeIf {
        (opcode == CMD_CAMERA || opcode == CMD_HEARTBEAT) &&
            payload.size == 1 && (payload[0].toInt() and 0xFF) == REFUSAL_BYTE
    }
}

/** `0x4F`: a byte as the logs and diagnostics print it. */
internal fun hexByte(value: Int): String = "0x" + (value and 0xFF).toString(16).uppercase().padStart(2, '0')
