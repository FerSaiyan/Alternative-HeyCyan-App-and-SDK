package com.fersaiyan.cyanbridge.glasses.offlineauth

import android.util.Log
import com.fersaiyan.cyanbridge.glasses.GlassesSession
import com.fersaiyan.cyanbridge.glasses.GlassesSessionCoordinator
import com.fersaiyan.cyanbridge.shared.glasses.blocksPeriodicPoll
import com.oudmon.ble.base.bluetooth.BleOperateManager
import com.oudmon.ble.base.communication.LargeDataHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Idle keep-alive for the HeyCyan command gate. Sends a `0x45` heartbeat (type 4) every 5 s while
 * a gated session is unlocked; without periodic traffic some firmwares re-lock the command gate
 * after idle and NAK `0x41`/`0x45`/`0x51` until reconnect. Any `03` NAK on this heartbeat is
 * caught by [HeyCyanAuthRawChannel]'s listener so the gate can re-unlock via the existing path.
 */
object HeyCyanKeepAliveHeartbeat {

    private const val TAG = "HeyCyanKeepAlive"
    internal const val INTERVAL_MS = 5_000L
    private const val HEARTBEAT_TYPE = 4

    private var job: Job? = null

    internal fun shouldStartKeepAlive(result: OfflineUnlockResult): Boolean =
        result == OfflineUnlockResult.SUCCESS || result == OfflineUnlockResult.ALREADY_UNLOCKED

    internal fun shouldSendHeartbeat(
        connected: Boolean,
        activeSession: GlassesSession?,
        gateBlocked: Boolean = false,
    ): Boolean = connected && !gateBlocked && !activeSession.blocksPeriodicPoll()

    @Synchronized
    fun onHeyCyanUnlocked(scope: CoroutineScope) = start(scope)

    @Synchronized
    internal fun start(
        scope: CoroutineScope,
        intervalMs: Long = INTERVAL_MS,
        isConnected: () -> Boolean = { BleOperateManager.getInstance().isConnected },
        activeSession: () -> GlassesSession? = { GlassesSessionCoordinator.currentSession() },
        isGateBlocked: () -> Boolean = { HeyCyanGateTrigger.syncBlockedBy() != null },
        sendHeartbeat: () -> Unit = { LargeDataHandler.getInstance().syncHeartBeat(HEARTBEAT_TYPE) },
        onError: (Throwable) -> Unit = { Log.w(TAG, "keep-alive heartbeat failed", it) },
    ) {
        job?.cancel()
        job = scope.launch {
            while (isActive) {
                delay(intervalMs)
                if (!isActive) break
                runCatching {
                    if (shouldSendHeartbeat(
                            connected = isConnected(),
                            activeSession = activeSession(),
                            gateBlocked = isGateBlocked(),
                        )
                    ) {
                        sendHeartbeat()
                    }
                }.onFailure(onError)
            }
        }
    }

    @Synchronized
    fun onHeyCyanDisconnected() {
        job?.cancel()
        job = null
    }
}
