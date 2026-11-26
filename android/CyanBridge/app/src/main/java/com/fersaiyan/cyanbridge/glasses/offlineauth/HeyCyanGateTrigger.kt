package com.fersaiyan.cyanbridge.glasses.offlineauth

import android.app.Activity
import android.util.Log
import com.fersaiyan.cyanbridge.ui.dialog.ExpressiveDialogs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference

 




object HeyCyanGateTrigger {

    private const val TAG = "HeyCyanGate"

    private val controller = HeyCyanGateController()
    private var activityRef: WeakReference<Activity> = WeakReference(null)
    @Volatile private var promptHandle: ExpressiveDialogs.Handle? = null
    @Volatile private var resultHandle: ExpressiveDialogs.Handle? = null

     
    @Volatile private var syncRetry: (suspend () -> Unit)? = null

    var enabled: Boolean
        get() = controller.enabled
        set(value) { controller.enabled = value }

     
    fun registerGatedRetry(retry: suspend () -> Unit) {
        syncRetry = retry
         
        controller.allowRetryAfterMissedPress()
    }
    fun clearGatedRetry() { syncRetry = null }

     





    fun syncBlockedBy(): OfflineUnlockResult? =
        HeyCyanGateState.lastUnlockResult?.takeIf { it in SYNC_BLOCKING_RESULTS }

     
    fun explain(activity: Activity, result: OfflineUnlockResult) = dismissPromptAndReport(activity, result)

    private val SYNC_BLOCKING_RESULTS = setOf(
        OfflineUnlockResult.ACTIVATION_UNAVAILABLE,
        OfflineUnlockResult.BOUND_TO_OTHER,
    )

     



    fun onHeyCyanConnected(activity: Activity, scope: CoroutineScope) {
        activityRef = WeakReference(activity)
        controller.onConnectionReset()
        HeyCyanAuthRawChannel.setNakListener { cmd -> onGatedNak(cmd, scope) }
        val connectedAt = android.os.SystemClock.uptimeMillis()
        scope.launch {
            awaitNotifications(connectedAt)
            val result = controller.onHeyCyanConnected(
                prompt = { showPrompt(activity) },
                onResult = { dismissPromptAndReport(activity, it) },
            )
            Log.i(TAG, "connect-time gate unlock result=$result")
        }
    }

     




    private suspend fun awaitNotifications(connectedAt: Long) {
        val deadline = connectedAt + NOTIFY_WAIT_MS
        while (HeyCyanAuthRawChannel.lastNotifyUptimeMs <= connectedAt &&
            android.os.SystemClock.uptimeMillis() < deadline
        ) {
            kotlinx.coroutines.delay(200)
        }
    }

    private const val NOTIFY_WAIT_MS = 10_000L

    fun onHeyCyanDisconnected() {
        controller.onConnectionReset()
        HeyCyanAuthRawChannel.setNakListener(null)
        syncRetry = null
        dismissPrompt()
        activityRef = WeakReference(null)
    }

    private fun onGatedNak(cmdId: Int, scope: CoroutineScope) {
        val activity = activityRef.get()
        val retry = syncRetry
        scope.launch {
            controller.onGatedNak(
                cmdId = cmdId,
                prompt = { activity?.let { showPrompt(it) } },
                onResult = { activity?.let { a -> dismissPromptAndReport(a, it) } },
                retry = retry,
            )
        }
    }

    private fun showPrompt(activity: Activity) {
        activity.runOnUiThread {
            dismissPrompt()
            dismissResult()  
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
