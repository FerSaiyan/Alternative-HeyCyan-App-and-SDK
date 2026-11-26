package com.fersaiyan.cyanbridge.glasses.offlineauth

import kotlin.random.Random

 












class SimulatedHeyCyanGlasses(
    private val capabilityByte: Int = HeyCyanAuthProtocol.CAP_M02S_BOTH_REQUIRED,
    private var bindStatus: Int = HeyCyanAuthProtocol.BIND_STATUS_UNBOUND,
    private val userPressesFrontButton: Boolean = true,
    private val symmetricAuth: HeyCyanSymmetricAuth = HeyCyanSymmetricAuth(),
    private val connected: Boolean = true,
    random: Random = Random(0x4357),
) : GlassesAuthTransport {

    private val challenge: ByteArray = ByteArray(HeyCyanAuthProtocol.CHALLENGE_LEN).also { random.nextBytes(it) }
    private var linkEncrypted = true  
    private var deviceAuthSatisfied = false
    private var frontButtonPressed = false

     
    fun cameraServes(): Boolean =
        linkEncrypted && deviceAuthSatisfied && bindStatus == HeyCyanAuthProtocol.BIND_STATUS_BOUND_SELF

     
    fun requestCameraCapture(): Boolean = cameraServes()

    override fun isConnected(): Boolean = connected

    override fun onPromptFrontButton() {
        if (userPressesFrontButton) frontButtonPressed = true
    }

    override suspend fun send(frame: ByteArray): AuthResponse {
        val head = frame.firstOrNull()?.toInt()?.and(0xFF)
        return when (head) {
            0xFE -> handleRcsp(frame)
            HeyCyanAuthProtocol.BC_HEADER -> handleBc(frame)
            else -> error("unknown frame header $head")
        }
    }

     

    private fun handleRcsp(frame: ByteArray): AuthResponse {
         
        if (frame.contentEquals(HeyCyanAuthProtocol.RCSP_RESET_AUTH)) {
            return AuthResponse(0xFE, byteArrayOf(HeyCyanAuthProtocol.RCSP_TYPE_CHALLENGE.toByte()) + challenge)
        }
         
        val respHeader = HeyCyanAuthProtocol.RCSP_HEADER.size
        if (frame.size == respHeader + 1 + HeyCyanAuthProtocol.CHALLENGE_LEN &&
            frame[respHeader].toInt() and 0xFF == HeyCyanAuthProtocol.RCSP_TYPE_RESPONSE
        ) {
            val response = frame.copyOfRange(respHeader + 1, frame.size)
            val ok = linkEncrypted && symmetricAuth.verify(challenge, response)
            if (ok) deviceAuthSatisfied = true
            return AuthResponse(
                0xFE,
                if (ok) byteArrayOf(HeyCyanAuthProtocol.RCSP_AUTH_OK.toByte(), 0, 0, 0, 0)
                else byteArrayOf(0x00, 0, 0, 0, 0),
            )
        }
        return AuthResponse(0xFE, byteArrayOf(0x00))
    }

     

    private fun handleBc(frame: ByteArray): AuthResponse {
        val parsed = HeyCyanAuthProtocol.parseBcFrame(frame)
            ?: error("bad 0xBC frame or CRC")  
        return when (parsed.opcode) {
            HeyCyanAuthProtocol.CMD_CAPABILITY -> capabilityReply()
            HeyCyanAuthProtocol.CMD_BIND -> bindReply(parsed.payload)
            HeyCyanAuthProtocol.CMD_CAMERA -> cameraReply(parsed.payload)
            else -> AuthResponse(parsed.opcode, byteArrayOf(0x00, 0x00))
        }
    }

    private fun capabilityReply(): AuthResponse {
         
        val payload = ByteArray(16)
        payload[0] = 0x01; payload[1] = 0x09; payload[2] = 0x01; payload[4] = 0x80.toByte()
        payload[HeyCyanAuthProtocol.CAPABILITY_BYTE_INDEX] = capabilityByte.toByte()
        return AuthResponse(HeyCyanAuthProtocol.CMD_CAPABILITY, payload)
    }

    private fun bindReply(payload: ByteArray): AuthResponse {
        val mode = payload.firstOrNull()?.toInt()?.and(0xFF)
        return when (mode) {
            HeyCyanAuthProtocol.BIND_MODE_STATUS ->
                AuthResponse(HeyCyanAuthProtocol.CMD_BIND, byteArrayOf(HeyCyanAuthProtocol.BIND_MODE_STATUS.toByte(), bindStatus.toByte()))

            HeyCyanAuthProtocol.BIND_MODE_BIND -> {
                 
                val ok = frontButtonPressed && deviceAuthSatisfied
                if (ok) bindStatus = HeyCyanAuthProtocol.BIND_STATUS_BOUND_SELF
                AuthResponse(
                    HeyCyanAuthProtocol.CMD_BIND,
                    byteArrayOf(
                        HeyCyanAuthProtocol.BIND_MODE_BIND.toByte(),
                        (if (ok) HeyCyanAuthProtocol.BIND_RESULT_OK else HeyCyanAuthProtocol.BIND_RESULT_REJECTED).toByte(),
                    ),
                )
            }

            HeyCyanAuthProtocol.BIND_MODE_UNBIND -> {
                bindStatus = HeyCyanAuthProtocol.BIND_STATUS_UNBOUND
                AuthResponse(HeyCyanAuthProtocol.CMD_BIND, byteArrayOf(HeyCyanAuthProtocol.BIND_MODE_UNBIND.toByte(), HeyCyanAuthProtocol.BIND_RESULT_OK.toByte()))
            }

            else -> AuthResponse(HeyCyanAuthProtocol.CMD_BIND, byteArrayOf(0x00, HeyCyanAuthProtocol.BIND_RESULT_REJECTED.toByte()))
        }
    }

    private fun cameraReply(payload: ByteArray): AuthResponse {
        val served = cameraServes()
         
        return AuthResponse(
            HeyCyanAuthProtocol.CMD_CAMERA,
            byteArrayOf(payload.firstOrNull() ?: 0x02, if (served) 0x01 else 0x00),
        )
    }
}
