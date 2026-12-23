package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.ble.GlassesReconnectPolicy
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSession
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSessionCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Reconnects glasses whose own SDK owns the Bluetooth link and does not reconnect by itself (MoYoung; the Mentra and
 * Meta SDKs do). The SDK finds the glasses with a short scan, which iOS only allows with the app in front, so attempts
 * are timed and wait for the app ([onForeground]).
 */
internal class IosSdkReconnect(
    private val scope: CoroutineScope,
    private val connect: suspend (identifier: String) -> Unit,
) {
    private val policy = GlassesReconnectPolicy(
        waitsInSystem = false,
        isHeld = { GlassesSessionCoordinator.currentSession() == GlassesSession.OTA },
        nowMs = ::platformElapsedRealtimeMillis,
    )
    private var job: Job? = null

    /** A connection to [identifier] starts now (pairing, Reconnect, app launch). */
    fun started(identifier: String) {
        job?.cancel()
        policy.select(identifier)
        policy.onAttempt()
    }

    /** The user disconnected, or chose other glasses. */
    fun stop() {
        job?.cancel()
        policy.stop()
    }

    fun onConnected() = policy.onConnected()

    fun onLost() {
        policy.onLost()
        schedule()
    }

    fun onBluetooth(on: Boolean) {
        policy.onBluetooth(on)
        if (on) schedule()
    }

    fun onForeground() {
        policy.wake()
        schedule()
    }

    private fun schedule() {
        val step = policy.next()
        // Nothing wanted, or an attempt is running: leave it alone.
        if (step == GlassesReconnectPolicy.Step.None) return
        val previous = job
        job = scope.launch {
            when (step) {
                GlassesReconnectPolicy.Step.None -> Unit
                is GlassesReconnectPolicy.Step.CheckAgain -> {
                    delay(step.delayMs)
                    schedule()
                }
                is GlassesReconnectPolicy.Step.Connect -> {
                    delay(step.delayMs)
                    if (IosBackgroundExecution.isInBackground || policy.next() !is GlassesReconnectPolicy.Step.Connect) return@launch
                    policy.onAttempt()
                    connect(step.identifier)
                }
            }
        }
        previous?.cancel()
    }
}
