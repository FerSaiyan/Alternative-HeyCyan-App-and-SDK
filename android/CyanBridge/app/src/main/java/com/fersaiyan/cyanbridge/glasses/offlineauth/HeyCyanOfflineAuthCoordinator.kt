package com.fersaiyan.cyanbridge.glasses.offlineauth

import android.util.Log
import com.fersaiyan.cyanbridge.glasses.offlineauth.server.HeyCyanServerAuthClient
import com.fersaiyan.cyanbridge.glasses.offlineauth.server.HeyCyanServerAuthConfigProvider
import com.fersaiyan.cyanbridge.glasses.offlineauth.server.HeyCyanServerGateUnlocker
import com.fersaiyan.cyanbridge.glasses.offlineauth.server.HeyCyanTicketCache
import com.fersaiyan.cyanbridge.glasses.offlineauth.server.PrefsTicketStore
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs

 















class HeyCyanOfflineAuthCoordinator(
     
    private val isEnabled: () -> Boolean = { AppPrefs.DeviceProfile.offlineNativeAuthEnabled.get() },
     
    private val transportFactory: (onPromptFrontButton: () -> Unit) -> GlassesAuthTransport = { prompt ->
        SdkGlassesAuthTransport(prompt)
    },
    private val symmetricAuth: HeyCyanSymmetricAuth = HeyCyanSymmetricAuth(),
     



    private val serverDeviceAuthFactory: (GlassesAuthTransport) -> (suspend () -> OfflineUnlockResult)? =
        ::defaultServerDeviceAuth,
     
    private val legacyDeviceAuthAllowed: Boolean = false,
) {
     




    suspend fun attemptOfflineUnlock(onPromptFrontButton: () -> Unit = {}): OfflineUnlockResult {
        val transport = transportFactory(onPromptFrontButton)
        val serverDeviceAuth = serverDeviceAuthFactory(transport)
        if (!isEnabled() && serverDeviceAuth == null) {
            Log.i(TAG, "offline auth disabled and server path inactive; not attempting")
            return OfflineUnlockResult.DISABLED
        }
        val machine = HeyCyanOfflineAuthStateMachine(
            transport,
            symmetricAuth,
            serverDeviceAuth = serverDeviceAuth,
            legacyDeviceAuthAllowed = legacyDeviceAuthAllowed,
        )
        val result = machine.unlock()
        HeyCyanGateState.recordRun(machine.lastCapabilityByte, machine.deviceAuthOk, machine.bindOk, result)
        Log.i(TAG, "offline unlock result=$result (server=${serverDeviceAuth != null}) steps=${machine.steps}")
        return result
    }

    companion object {
        const val TAG = "HeyCyanOfflineAuth"

         
        private fun defaultServerDeviceAuth(transport: GlassesAuthTransport): (suspend () -> OfflineUnlockResult)? {
            if (!HeyCyanServerAuthConfigProvider.isActive()) return null
            val mac = AppPrefs.DeviceProfile.lastMac.get()?.takeIf { it.isNotBlank() } ?: return null
            val config = HeyCyanServerAuthConfigProvider.fromBuildConfig()
            val unlocker = HeyCyanServerGateUnlocker(
                transport = transport,
                api = HeyCyanServerAuthClient(config),
                cache = HeyCyanTicketCache(PrefsTicketStore()),
                config = config,
                log = { Log.i(TAG, "server-gate: $it") },
                clockPayload = { com.oudmon.ble.base.communication.bigData.bean.SyncTime(1).subData },
            )
            return { unlocker.unlock(mac).toOfflineResult() }
        }
    }
}

 










internal class SdkGlassesAuthTransport(
    private val promptFrontButton: () -> Unit,
    private val channel: HeyCyanAuthRawChannel = HeyCyanAuthRawChannel,
     
    private val commandTimeoutMs: Long = 6_000L,
     



    private val bindArmTimeoutMs: Long = HeyCyanAuthProtocol.BIND_BUTTON_WINDOW_MS + 5_000L,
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
