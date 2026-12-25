package com.fersaiyan.cyanbridge.glasses.offlineauth

import android.app.Activity
import android.util.Log
import com.fersaiyan.cyanbridge.ui.dialog.ExpressiveDialogs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference

/**
 * App-wide glue that drives [HeyCyanGateController] from the real connection/notify events and shows
 * the Material 3 prompts. Pure orchestration lives in the controller (unit tested); this object only
 * wires Android: the activity for dialogs, the raw-notify NAK listener, and the coroutine scope.
 */
object HeyCyanGateTrigger {

    private const val TAG = "HeyCyanGate"

    private val controller = HeyCyanGateController(::androidOfflineAuthCoordinator)
    private var activityRef: WeakReference<Activity> = WeakReference(null)
    @Volatile private var connected = false
    @Volatile private var connectJob: kotlinx.coroutines.Job? = null
    @Volatile private var promptHandle: ExpressiveDialogs.Handle? = null
    @Volatile private var resultHandle: ExpressiveDialogs.Handle? = null

    /** The current gated-command retry (set by the media sync coordinator while a sync is running). */
    @Volatile private var syncRetry: (suspend () -> Unit)? = null

    private val refusalsInWork = java.util.concurrent.atomic.AtomicInteger(0)

    /** A refused command is being dealt with: the unlock, its prompt, or the resend of the command. */
    val isHandlingRefusal: Boolean get() = refusalsInWork.get() > 0

    /** After a refusal: until the unlock ended or [resent] says that it sent the refused command again. */
    suspend fun awaitUnlock(resent: () -> Boolean) {
        // The refusal reaches the unlock through its own listener, about when it reaches the caller.
        kotlinx.coroutines.delay(500)
        kotlinx.coroutines.withTimeoutOrNull(UNLOCK_TIMEOUT_MS) {
            while (!resent() && isHandlingRefusal) kotlinx.coroutines.delay(200)
        }
    }

    /** Why the glasses refused, from the unlock that followed; the general activation step when it did not say. */
    fun refusalMessage(): String {
        val result = HeyCyanGateState.lastUnlockResult
            ?.takeIf { it != OfflineUnlockResult.SUCCESS && it != OfflineUnlockResult.ALREADY_UNLOCKED }
        return result?.let(HeyCyanGatePrompt::textFor)?.second
            ?: com.fersaiyan.cyanbridge.shared.glasses.HeyCyanSyncChecks.TRANSFER_REFUSED
    }

    /** Uptime of the last refused glasses command (`0x41`), 0 when none was refused. */
    @Volatile var lastControlRefusalAt: Long = 0L
        private set

    var enabled: Boolean
        get() = controller.enabled
        set(value) { controller.enabled = value }

    /** Media sync registers the re-send of its gated command so a `03` NAK can retry it once. */
    fun registerGatedRetry(retry: suspend () -> Unit) {
        syncRetry = retry
        // Starting a sync is a user action: after a missed press it may prompt again.
        controller.allowRetryAfterMissedPress()
    }
    fun clearGatedRetry() { syncRetry = null }

    /**
     * Why a media sync cannot start on this connection, or null when it may try: the glasses already
     * refused activation in a way another attempt on this connection cannot change (they need online
     * activation this build can't do, or another app is their registered controller). The glasses would
     * refuse the Wi-Fi start, so the sync should stop at once with [explain] instead of timing out.
     */
    fun syncBlockedBy(): OfflineUnlockResult? =
        HeyCyanGateState.lastUnlockResult?.takeIf { it in HeyCyanGateController.SYNC_BLOCKING_RESULTS }

    /** Shows the explanation for [result] (same popup as after an unlock attempt). */
    fun explain(activity: Activity, result: OfflineUnlockResult) = dismissPromptAndReport(activity, result)

    /** True while the front-button prompt or a result popup from this flow is on screen. */
    fun isShowingPopup(): Boolean = promptHandle?.isOpen == true || resultHandle?.isOpen == true

    /**
     * Called once per HeyCyan (re)connect (from the connection coordinator). Registers the NAK listener
     * and runs the unlock if the unit requires it. [onSettled] receives the connect-time result.
     */
    fun onHeyCyanConnected(
        activity: Activity,
        scope: CoroutineScope,
        onSettled: (OfflineUnlockResult) -> Unit = {},
    ) {
        connected = true
        activityRef = WeakReference(activity)
        controller.onConnectionReset()
        HeyCyanAuthRawChannel.setNakListener { cmd -> onGatedNak(cmd, scope) }
        val connectedAt = android.os.SystemClock.uptimeMillis()
        connectJob?.cancel()
        connectJob = scope.launch {
            awaitNotifications(connectedAt)
            val result = controller.onHeyCyanConnected(
                prompt = { showPrompt(activity) },
                onResult = { dismissPromptAndReport(activity, it) },
            )
            Log.i(TAG, "connect-time gate unlock result=$result")
            if (connected && HeyCyanKeepAliveHeartbeat.shouldStartKeepAlive(result)) {
                HeyCyanKeepAliveHeartbeat.onHeyCyanUnlocked(scope)
            }
            onSettled(result)
        }
    }

    /**
     * The connect event arrives before the SDK has enabled notifications (on a test rig the first raw write went
     * out 3 ms before onServiceDiscovered and its reply was lost, ending in TRANSPORT_ERROR). Wait for the first
     * vendor notify of this connection (the SDK's own connect-time reads produce one), at most [NOTIFY_WAIT_MS].
     */
    private suspend fun awaitNotifications(connectedAt: Long) {
        val deadline = connectedAt + NOTIFY_WAIT_MS
        while (HeyCyanAuthRawChannel.lastNotifyUptimeMs <= connectedAt &&
            android.os.SystemClock.uptimeMillis() < deadline
        ) {
            kotlinx.coroutines.delay(200)
        }
    }

    private const val NOTIFY_WAIT_MS = 10_000L
    private const val GLASSES_CONTROL = 0x41

    /** The front-button window is 20 s; the rest is the unlock's own exchange. */
    private const val UNLOCK_TIMEOUT_MS = 45_000L

    fun onHeyCyanDisconnected() {
        connected = false
        connectJob?.cancel()
        connectJob = null
        HeyCyanKeepAliveHeartbeat.onHeyCyanDisconnected()
        controller.onConnectionReset()
        HeyCyanAuthRawChannel.setNakListener(null)
        syncRetry = null
        dismissPrompt()
        activityRef = WeakReference(null)
    }

    private fun onGatedNak(cmdId: Int, scope: CoroutineScope) {
        val activity = activityRef.get()
        val retry = syncRetry
        if (cmdId == GLASSES_CONTROL) lastControlRefusalAt = android.os.SystemClock.uptimeMillis()
        refusalsInWork.incrementAndGet()
        scope.launch {
            val result = controller.onGatedNak(
                cmdId = cmdId,
                prompt = { activity?.let { showPrompt(it) } },
                onResult = { activity?.let { a -> dismissPromptAndReport(a, it) } },
                retry = retry,
            )
            if (connected && HeyCyanKeepAliveHeartbeat.shouldStartKeepAlive(result)) {
                HeyCyanKeepAliveHeartbeat.onHeyCyanUnlocked(scope)
            }
        }.invokeOnCompletion { refusalsInWork.decrementAndGet() }
    }

    private fun showPrompt(activity: Activity) {
        activity.runOnUiThread {
            dismissPrompt()
            dismissResult() // an earlier result popup must not cover the new prompt
            promptHandle = HeyCyanGatePrompt.showFrontButtonPrompt(
                activity = activity,
                windowMs = HeyCyanAuthProtocol.BIND_BUTTON_WINDOW_MS,
                onCancel = { promptHandle = null },
            )
        }
    }

    private fun dismissPromptAndReport(activity: Activity, result: OfflineUnlockResult) {
        activity.runOnUiThread {
            dismissPrompt()
            dismissResult()
            resultHandle = HeyCyanGatePrompt.showResult(activity, result)
        }
    }

    private fun dismissPrompt() {
        promptHandle?.dismiss()
        promptHandle = null
    }

    private fun dismissResult() {
        resultHandle?.dismiss()
        resultHandle = null
    }
}
