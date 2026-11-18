package com.fersaiyan.cyanbridge.glasses.offlineauth

import android.util.Log
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.oudmon.ble.base.bluetooth.BleOperateManager
import com.oudmon.ble.base.communication.LargeDataHandler
import com.oudmon.ble.base.communication.bigData.resp.GlassModelControlResponse
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

 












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
        Log.i(TAG, "offline unlock result=$result steps=${machine.steps}")
        return result
    }

    companion object {
        const val TAG = "HeyCyanOfflineAuth"
    }
}

 













internal class SdkGlassesAuthTransport(
    private val promptFrontButton: () -> Unit,
    private val commandTimeoutMs: Long = HeyCyanAuthProtocol.BIND_BUTTON_WINDOW_MS + 5_000L,
) : GlassesAuthTransport {

    override fun isConnected(): Boolean = BleOperateManager.getInstance().isConnected

    override fun onPromptFrontButton() = promptFrontButton()

    override suspend fun send(frame: ByteArray): AuthResponse = withTimeout(commandTimeoutMs) {
        suspendCancellableCoroutine { cont ->
            runCatching {
                LargeDataHandler.getInstance().glassesControl(frame) { cmdType, response ->
                    if (cont.isActive) cont.resume(responseFrom(cmdType, response))
                }
            }.onFailure { cont.resumeIfActive(it) }
        }
    }

    private fun CancellableContinuation<AuthResponse>.resumeIfActive(t: Throwable) {
        if (isActive) resumeWithException(t)
    }

     




    private fun responseFrom(cmdType: Int, response: GlassModelControlResponse): AuthResponse =
        AuthResponse(opcode = cmdType, payload = rawPayloadOf(response))

    private fun rawPayloadOf(response: GlassModelControlResponse): ByteArray {
         
         
         
         
         
        val ok = response.errorCode == 0
        return byteArrayOf(if (ok) HeyCyanAuthProtocol.BIND_RESULT_OK.toByte() else HeyCyanAuthProtocol.BIND_RESULT_REJECTED.toByte())
    }
}
