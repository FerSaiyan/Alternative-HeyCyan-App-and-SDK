package com.fersaiyan.cyanbridge.glasses.offlineauth

 










object HeyCyanAuthProtocol {

     
     
     

    const val BC_HEADER = 0xBC

     
    const val CMD_CAPABILITY = 0x47

     




    const val CMD_CLOCK = 0x40

     
    const val CMD_BIND = 0x71

     
    const val CMD_CAMERA = 0x41

     



    const val CMD_PARAM_STORE_DEAD_END = 0x72

     
     
     
     

    const val CAPABILITY_BYTE_INDEX = 8
    const val CAP_DEVICE_AUTH_REQUIRED = 0x40
    const val CAP_BIND_REQUIRED = 0x10
    const val CAP_PRESENT = 0x80

     
    const val CAP_M02S_BOTH_REQUIRED = 0xD0

     

    const val BIND_MODE_STATUS = 3
    const val BIND_MODE_BIND = 2
    const val BIND_MODE_UNBIND = 4
    const val BIND_BUTTON_WINDOW_MS = 20_000L

    const val BIND_STATUS_UNBOUND = 0
    const val BIND_STATUS_BOUND_SELF = 1
    const val BIND_STATUS_BOUND_OTHER = 2

    const val BIND_RESULT_OK = 1
    const val BIND_RESULT_REJECTED = 0

     
     
     
     
     
     
     

    const val SERVER_BIND_LINKED = 1
    const val SERVER_BIND_UNREGISTERED = 2
    const val SERVER_BIND_OTHER_CONTROLLER = 0

     
    fun serverBindPressed(payload: ByteArray): Boolean =
        payload.size >= 2 && (payload[0].toInt() and 0xFF) == BIND_MODE_BIND && (payload[1].toInt() and 0xFF) != 0

     
    val DEFAULT_USER_ID: ByteArray = byteArrayOf(0x01)

     
     

    val RCSP_HEADER: ByteArray = byteArrayOf(0xFE.toByte(), 0xDC.toByte(), 0xBA.toByte())

     



    val RCSP_RESET_AUTH: ByteArray = byteArrayOf(
        0xFE.toByte(), 0xDC.toByte(), 0xBA.toByte(), 0xC0.toByte(),
        0x06, 0x00, 0x02, 0x00, 0x01, 0xEF.toByte(),
    )

     
    const val RCSP_TYPE_CHALLENGE = 0x00

     
    const val RCSP_TYPE_RESPONSE = 0x01

     
    const val RCSP_AUTH_OK = 0x02

    const val CHALLENGE_LEN = 16

     



    val DEFAULT_LINK_KEY: ByteArray = byteArrayOf(
        0x06, 0x77, 0x5f.toByte(), 0x87.toByte(), 0x91.toByte(), 0x8d.toByte(), 0xd4.toByte(), 0x23,
        0x00, 0x5d, 0xf1.toByte(), 0xd8.toByte(), 0xcf.toByte(), 0x0c, 0x14, 0x2b,
    )

     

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

     
    data class BcFrame(val opcode: Int, val payload: ByteArray) {
        override fun equals(other: Any?): Boolean =
            this === other || (other is BcFrame && opcode == other.opcode && payload.contentEquals(other.payload))

        override fun hashCode(): Int = 31 * opcode + payload.contentHashCode()
    }

     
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

     

     
    fun clockFrame(timeRecord: ByteArray): ByteArray = bcFrame(CMD_CLOCK, timeRecord)

     
    const val CLOCK_RECORD_LEN = 9

     





    fun clockRecordInZone(base: ByteArray, nowMillis: Long, zone: java.util.TimeZone): ByteArray {
        val c = java.util.Calendar.getInstance(zone).apply { timeInMillis = nowMillis + 1_000L }
        fun bcd(v: Int): Byte = (((v / 10) shl 4) or (v % 10)).toByte()
        val out = base.copyOf(CLOCK_RECORD_LEN)
        out[0] = bcd(c.get(java.util.Calendar.YEAR) % 2000)
        out[1] = bcd(c.get(java.util.Calendar.MONTH) + 1)
        out[2] = bcd(c.get(java.util.Calendar.DAY_OF_MONTH))
        out[3] = bcd(c.get(java.util.Calendar.HOUR_OF_DAY))
        out[4] = bcd(c.get(java.util.Calendar.MINUTE))
        out[5] = bcd(c.get(java.util.Calendar.SECOND))
        val offsetHours = zone.getOffset(nowMillis) / 3_600_000f
        out[7] = ((((24f + offsetHours) % 24f) * 2f) + 1f).toInt().toByte()
        out[8] = 0x01
        return out
    }

     
    val TICKET_CLOCK_ZONE: java.util.TimeZone = java.util.TimeZone.getTimeZone("GMT+08:00")

     
    fun capabilityQueryFrame(): ByteArray = bcFrame(CMD_CAPABILITY, byteArrayOf(0x01, 0x00))

     
    fun bindStatusFrame(userId: ByteArray = DEFAULT_USER_ID): ByteArray =
        bcFrame(CMD_BIND, bindPayload(BIND_MODE_STATUS, userId))

     
    fun bindRequestFrame(userId: ByteArray = DEFAULT_USER_ID): ByteArray =
        bcFrame(CMD_BIND, bindPayload(BIND_MODE_BIND, userId))

     
    fun unbindFrame(userId: ByteArray = DEFAULT_USER_ID): ByteArray =
        bcFrame(CMD_BIND, bindPayload(BIND_MODE_UNBIND, userId))

    private fun bindPayload(mode: Int, userId: ByteArray): ByteArray =
        ByteArray(2 + userId.size).also {
            it[0] = mode.toByte()
            it[1] = userId.size.toByte()
            userId.copyInto(it, 2)
        }

     
    fun photoFrame(): ByteArray = bcFrame(CMD_CAMERA, byteArrayOf(0x02, 0x01, 0x01))

     
    fun videoStartFrame(): ByteArray = bcFrame(CMD_CAMERA, byteArrayOf(0x02, 0x01, 0x02))

     

     
    fun authResetFrame(): ByteArray = RCSP_RESET_AUTH.copyOf()

     





    fun authResponseFrame(response: ByteArray): ByteArray {
        require(response.size == CHALLENGE_LEN) { "auth response must be $CHALLENGE_LEN bytes" }
        return ByteArray(RCSP_HEADER.size + 1 + CHALLENGE_LEN).also {
            RCSP_HEADER.copyInto(it, 0)
            it[RCSP_HEADER.size] = RCSP_TYPE_RESPONSE.toByte()
            response.copyInto(it, RCSP_HEADER.size + 1)
        }
    }

     

    data class AuthRequirement(val deviceAuthRequired: Boolean, val bindRequired: Boolean) {
        val anyRequired: Boolean get() = deviceAuthRequired || bindRequired
    }

    fun parseCapability(capabilityByte: Int): AuthRequirement = AuthRequirement(
        deviceAuthRequired = capabilityByte and CAP_DEVICE_AUTH_REQUIRED != 0,
        bindRequired = capabilityByte and CAP_BIND_REQUIRED != 0,
    )

     
    fun capabilityByteOf(payload: ByteArray): Int? =
        if (payload.size > CAPABILITY_BYTE_INDEX) payload[CAPABILITY_BYTE_INDEX].toInt() and 0xFF else null

     
    fun bindStatusOf(payload: ByteArray): Int? =
        if (payload.size > 1) payload[1].toInt() and 0xFF else null
}
