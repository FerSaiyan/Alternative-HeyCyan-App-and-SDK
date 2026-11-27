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

     




    @Volatile
    private var settledFailure: OfflineUnlockResult? = null

    @Volatile
    private var explainOnNextNak = false

     
    fun onConnectionReset() {
        connectionUnlockDone = false
        missedPress = false
        settledFailure = null
        explainOnNextNak = false
        HeyCyanGateState.clear()
    }

     
    fun allowRetryAfterMissedPress() {
        missedPress = false
         
         
        if (settledFailure != OfflineUnlockResult.ACTIVATION_UNAVAILABLE) settledFailure = null
        explainOnNextNak = true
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
        if (result in STOP_RESULTS) settledFailure = result
         
        if (result != OfflineUnlockResult.TRANSPORT_ERROR && result != OfflineUnlockResult.NOT_CONNECTED) {
            connectionUnlockDone = true
            onResult(result)
        } else {
             
             
             
            Log.i(TAG, "connect-time gate check inconclusive ($result); no popup")
        }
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
        settledFailure?.let { settled ->
            if (explainOnNextNak) {
                explainOnNextNak = false
                onResult(settled)
            }
            Log.i(TAG, "gated command 0x%02X NAKed; gate settled as %s on this connection".format(cmdId, settled))
            return settled
        }
        Log.i(TAG, "gated command 0x%02X returned the 03 NAK; attempting offline unlock".format(cmdId))
        val result = runUnlock(prompt)
         
        if (result == OfflineUnlockResult.IN_PROGRESS) return result
        explainOnNextNak = false
        if (result == OfflineUnlockResult.BIND_REJECTED) missedPress = true
        if (result in STOP_RESULTS) settledFailure = result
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

         
        val STOP_RESULTS = setOf(
            OfflineUnlockResult.ACTIVATION_UNAVAILABLE,
            OfflineUnlockResult.AUTH_FAILED,
            OfflineUnlockResult.BOUND_TO_OTHER,
        )
    }
}
