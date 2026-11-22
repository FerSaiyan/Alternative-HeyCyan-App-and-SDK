package com.fersaiyan.cyanbridge.glasses.offlineauth

import android.util.Log
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs

 












class HeyCyanOfflineAuthCoordinator(
     
    private val isEnabled: () -> Boolean = { AppPrefs.DeviceProfile.offlineNativeAuthEnabled.get() },
     
    private val transportFactory: (onPromptFrontButton: () -> Unit) -> GlassesAuthTransport = { prompt ->
        SdkGlassesAuthTransport(prompt)
    },
    private val symmetricAuth: HeyCyanSymmetricAuth = HeyCyanSymmetricAuth(),
) {
     




    suspend fun attemptOfflineUnlock(onPromptFrontButton: () -> Unit = {}): OfflineUnlockResult {
        if (!isEnabled()) {
            Log.i(TAG, "offline native auth disabled; not attempting")
            return OfflineUnlockResult.DISABLED
        }
        val transport = transportFactory(onPromptFrontButton)
        val machine = HeyCyanOfflineAuthStateMachine(transport, symmetricAuth)
        val result = machine.unlock()
        HeyCyanGateState.recordRun(machine.lastCapabilityByte, machine.deviceAuthOk, machine.bindOk, result)
        Log.i(TAG, "offline unlock result=$result steps=${machine.steps}")
        return result
    }

    companion object {
        const val TAG = "HeyCyanOfflineAuth"
    }
}

 










internal class SdkGlassesAuthTransport(
    private val promptFrontButton: () -> Unit,
    private val channel: HeyCyanAuthRawChannel = HeyCyanAuthRawChannel,
     
    private val commandTimeoutMs: Long = 6_000L,
     
    private val bindArmTimeoutMs: Long = 8_000L,
) : GlassesAuthTransport {

    override fun isConnected(): Boolean = channel.isConnected()

    override fun onPromptFrontButton() = promptFrontButton()

    override suspend fun send(frame: ByteArray): AuthResponse {
        return when (val head = frame.firstOrNull()?.toInt()?.and(0xFF)) {
            0xFE -> {
                 
                val reply = channel.exchange(frame, commandTimeoutMs) { channel.isRcspReply(it) }
                AuthResponse(opcode = 0xFE, payload = reply.copyOfRange(HeyCyanAuthProtocol.RCSP_HEADER.size, reply.size))
            }
            HeyCyanAuthProtocol.BC_HEADER -> {
                val request = HeyCyanAuthProtocol.parseBcFrame(frame)
                    ?: error("malformed outbound 0xBC frame")
                val op = request.opcode
                val isBindArm = op == HeyCyanAuthProtocol.CMD_BIND &&
                    request.payload.firstOrNull()?.toInt()?.and(0xFF) == HeyCyanAuthProtocol.BIND_MODE_BIND
                val timeout = if (isBindArm) bindArmTimeoutMs else commandTimeoutMs
                val reply = channel.exchange(frame, timeout) { channel.isBcReply(it, op) }
                val parsed = HeyCyanAuthProtocol.parseBcFrame(reply)
                    ?: error("malformed 0xBC reply for op=0x%02X".format(op))
                AuthResponse(opcode = parsed.opcode, payload = parsed.payload)
            }
            else -> error("unknown auth frame header $head")
        }
    }
}
