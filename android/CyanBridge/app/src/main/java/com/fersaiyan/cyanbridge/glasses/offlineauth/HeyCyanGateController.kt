package com.fersaiyan.cyanbridge.glasses.offlineauth

import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

 















class HeyCyanGateController(
    private val coordinatorFactory: () -> HeyCyanOfflineAuthCoordinator = {
        HeyCyanOfflineAuthCoordinator(isEnabled = { true })
    },
) {
    @Volatile
    var enabled: Boolean = DEFAULT_ENABLED

    private val unlocking = AtomicBoolean(false)

    @Volatile
    private var connectionUnlockDone = false

     




    @Volatile
    private var missedPress = false

     
    fun onConnectionReset() {
        connectionUnlockDone = false
        missedPress = false
        HeyCyanGateState.clear()
    }

     
    fun allowRetryAfterMissedPress() {
        missedPress = false
    }

     




    suspend fun onHeyCyanConnected(
        prompt: () -> Unit = {},
        onResult: (OfflineUnlockResult) -> Unit = {},
    ): OfflineUnlockResult {
        if (!enabled) return OfflineUnlockResult.DISABLED
        if (connectionUnlockDone) return OfflineUnlockResult.ALREADY_UNLOCKED
        val result = runUnlock(prompt)
        if (result == OfflineUnlockResult.IN_PROGRESS) return result
        if (result == OfflineUnlockResult.BIND_REJECTED) missedPress = true
         
        if (result != OfflineUnlockResult.TRANSPORT_ERROR && result != OfflineUnlockResult.NOT_CONNECTED) {
            connectionUnlockDone = true
        }
        onResult(result)
        return result
    }

     



    suspend fun onGatedNak(
        cmdId: Int,
        prompt: () -> Unit = {},
        onResult: (OfflineUnlockResult) -> Unit = {},
        retry: (suspend () -> Unit)? = null,
    ): OfflineUnlockResult {
        HeyCyanGateState.recordNak(cmdId)
        if (!enabled) return OfflineUnlockResult.DISABLED
        if (missedPress) {
            Log.i(TAG, "gated command 0x%02X NAKed after a missed press; waiting for a reconnect or user action".format(cmdId))
            return OfflineUnlockResult.BIND_REJECTED
        }
        Log.i(TAG, "gated command 0x%02X returned the 03 NAK; attempting offline unlock".format(cmdId))
        val result = runUnlock(prompt)
         
        if (result == OfflineUnlockResult.IN_PROGRESS) return result
        if (result == OfflineUnlockResult.BIND_REJECTED) missedPress = true
        connectionUnlockDone = connectionUnlockDone ||
            result == OfflineUnlockResult.SUCCESS || result == OfflineUnlockResult.ALREADY_UNLOCKED
        onResult(result)
        if (result == OfflineUnlockResult.SUCCESS || result == OfflineUnlockResult.ALREADY_UNLOCKED) {
            runCatching { retry?.invoke() }
                .onFailure { Log.w(TAG, "post-unlock command retry failed", it) }
        }
        return result
    }

    private suspend fun runUnlock(prompt: () -> Unit): OfflineUnlockResult {
        if (!unlocking.compareAndSet(false, true)) {
            Log.i(TAG, "offline unlock already in progress; skipping concurrent trigger")
            return OfflineUnlockResult.IN_PROGRESS
        }
        return try {
            coordinatorFactory().attemptOfflineUnlock(onPromptFrontButton = prompt)
        } finally {
            unlocking.set(false)
        }
    }

    companion object {
        const val TAG = "HeyCyanGate"

         
        const val DEFAULT_ENABLED = true
    }
}
