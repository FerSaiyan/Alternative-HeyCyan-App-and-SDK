package com.fersaiyan.cyanbridge.glasses.offlineauth

import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import kotlinx.atomicfu.atomic
import kotlin.concurrent.Volatile

/**
 * Orchestrates WHEN the HeyCyan post-update command gate is opened, so users never
 * need the official HeyCyan app:
 *
 *  - [onHeyCyanConnected]: once per (re)connect, query the capability and — only if the unit reports
 *    device-auth/bind required — run the offline unlock. A unit that advertises no requirement is left
 *    untouched (NOT_REQUIRED), so ordinary glasses are undisturbed.
 *  - [onGatedNak]: reactive path. When a gated command (0x41/0x45/0x51/0x52) gets the 1-byte `03` NAK, run the
 *    unlock and, on success, retry that command exactly once.
 *
 * Enabled by DEFAULT ([enabled] = true). The `offline_native_auth_enabled` preference remains as a
 * manual off switch a settings toggle can map to [enabled]; it is no longer required to be ON.
 *
 * The unlock itself is pure (coordinator + state machine + transport seam), so this controller is unit
 * tested against the simulated glasses with no device.
 */
class HeyCyanGateController(
    private val coordinatorFactory: () -> HeyCyanOfflineAuthCoordinator,
) {
    @Volatile
    var enabled: Boolean = DEFAULT_ENABLED

    private val unlocking = atomic(false)

    @Volatile
    private var connectionUnlockDone = false

    /**
     * The user missed the front-button window on this connection. Background gated commands (sent every ~20 s)
     * then stop re-prompting; a reconnect or a user action ([allowRetryAfterMissedPress], e.g. starting a sync)
     * tries again. Seen on a test rig: without it the user got a new prompt + "Button not pressed" every 40 s.
     */
    @Volatile
    private var missedPress = false

    /**
     * A result that retrying on this connection cannot change (see [STOP_RESULTS]). Background gated
     * commands then stop re-running the unlock and stop re-showing the popup every ~20 s; the result is
     * shown again only once after a user action (e.g. starting a sync).
     */
    @Volatile
    private var settledFailure: OfflineUnlockResult? = null

    @Volatile
    private var explainOnNextNak = false

    /** New BLE connection: clear the per-connection latch and the recorded gate state. */
    fun onConnectionReset() {
        connectionUnlockDone = false
        missedPress = false
        settledFailure = null
        explainOnNextNak = false
        HeyCyanGateState.clear()
    }

    /** A user action (e.g. a sync tap) may prompt again after a missed press. */
    fun allowRetryAfterMissedPress() {
        missedPress = false
        // A refused ticket may be refetched after a user action; a unit that needs activation this build
        // cannot do stays settled, but the user gets the explanation once more.
        if (settledFailure != OfflineUnlockResult.ACTIVATION_UNAVAILABLE) settledFailure = null
        explainOnNextNak = true
    }

    /**
     * Run the unlock once for this connection. [prompt] fires when the ~20 s front-button window opens;
     * [onResult] reports the terminal result (for a success/failure popup). Safe to call more than once
     * per connection — only the first attempt that needs work runs.
     */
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
        // Latch only on a settled outcome so a transient error can be retried on the next trigger.
        if (result != OfflineUnlockResult.TRANSPORT_ERROR && result != OfflineUnlockResult.NOT_CONNECTED) {
            connectionUnlockDone = true
            onResult(result)
        } else {
            // Nothing was refused: many glasses never answer the capability query (no gate on their firmware).
            // A popup here would warn users of glasses that need no activation on every connection; if the
            // glasses do refuse a command later, the refusal path runs the unlock again and reports.
            PlatformLogger.i(TAG, "connect-time gate check inconclusive ($result); no popup")
        }
        return result
    }

    /**
     * React to a gated-command `03` NAK: run the unlock, then retry the command once on success.
     * [retry] re-issues the command that was NAKed (e.g. the sync transfer command).
     */
    suspend fun onGatedNak(
        cmdId: Int,
        prompt: () -> Unit = {},
        onResult: (OfflineUnlockResult) -> Unit = {},
        retry: (suspend () -> Unit)? = null,
    ): OfflineUnlockResult {
        HeyCyanGateState.recordNak(cmdId)
        if (!enabled) return OfflineUnlockResult.DISABLED
        if (missedPress) {
            PlatformLogger.i(TAG, "gated command ${hexByte(cmdId)} NAKed after a missed press; waiting for a reconnect or user action")
            return OfflineUnlockResult.BIND_REJECTED
        }
        settledFailure?.let { settled ->
            if (explainOnNextNak) {
                explainOnNextNak = false
                onResult(settled)
            }
            PlatformLogger.i(TAG, "gated command ${hexByte(cmdId)} NAKed; gate settled as $settled on this connection")
            return settled
        }
        PlatformLogger.i(TAG, "gated command ${hexByte(cmdId)} returned the 03 NAK; attempting offline unlock")
        val result = runUnlock(prompt)
        // A concurrent trigger is already unlocking: no popup, no latch, no retry (the running one reports).
        if (result == OfflineUnlockResult.IN_PROGRESS) return result
        explainOnNextNak = false
        if (result == OfflineUnlockResult.BIND_REJECTED) missedPress = true
        if (result in STOP_RESULTS) settledFailure = result
        connectionUnlockDone = connectionUnlockDone ||
            result == OfflineUnlockResult.SUCCESS || result == OfflineUnlockResult.ALREADY_UNLOCKED
        onResult(result)
        if (result == OfflineUnlockResult.SUCCESS || result == OfflineUnlockResult.ALREADY_UNLOCKED) {
            runCatching { retry?.invoke() }
                .onFailure { PlatformLogger.w(TAG, "post-unlock command retry failed", it) }
        }
        return result
    }

    private suspend fun runUnlock(prompt: () -> Unit): OfflineUnlockResult {
        if (!unlocking.compareAndSet(expect = false, update = true)) {
            PlatformLogger.i(TAG, "offline unlock already in progress; skipping concurrent trigger")
            return OfflineUnlockResult.IN_PROGRESS
        }
        return try {
            coordinatorFactory().attemptOfflineUnlock(onPromptFrontButton = prompt)
        } finally {
            unlocking.value = false
        }
    }

    companion object {
        const val TAG = "HeyCyanGate"

        /** The automatic gate unlock is on by default (the pref remains as a manual off switch). */
        const val DEFAULT_ENABLED = true

        /** Outcomes that another attempt on the same connection cannot change without a user action. */
        val STOP_RESULTS = setOf(
            OfflineUnlockResult.ACTIVATION_UNAVAILABLE,
            OfflineUnlockResult.AUTH_FAILED,
            OfflineUnlockResult.BOUND_TO_OTHER,
        )

        /** Outcomes after which the glasses refuse a media sync too, whatever the user does on this connection. */
        val SYNC_BLOCKING_RESULTS = setOf(
            OfflineUnlockResult.ACTIVATION_UNAVAILABLE,
            OfflineUnlockResult.BOUND_TO_OTHER,
        )
    }
}
