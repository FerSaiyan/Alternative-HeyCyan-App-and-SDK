package com.fersaiyan.cyanbridge.shared.live.video

import com.fersaiyan.cyanbridge.shared.platform.HttpRequest
import com.fersaiyan.cyanbridge.shared.platform.IosHttpTransport
import com.fersaiyan.cyanbridge.shared.platform.IosProAccountPlatform
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import platform.Network.nw_interface_type_cellular
import platform.Network.nw_path_get_status
import platform.Network.nw_path_monitor_cancel
import platform.Network.nw_path_monitor_create_with_type
import platform.Network.nw_path_monitor_set_queue
import platform.Network.nw_path_monitor_set_update_handler
import platform.Network.nw_path_monitor_start
import platform.Network.nw_path_status_satisfiable
import platform.Network.nw_path_status_satisfied
import platform.darwin.dispatch_queue_create
import kotlin.coroutines.resume

/** Whether the AI can be reached while the phone is on the glasses' Wi-Fi, which has no internet. */
@OptIn(ExperimentalForeignApi::class)
internal object IosMobileData {
    private const val TAG = "GlassesLiveVideo"
    private val queue = dispatch_queue_create("cyanbridge.live.path", null)

    /** Mobile data is on, has a signal and is allowed for this app. */
    suspend fun isAvailable(): Boolean {
        val monitor = nw_path_monitor_create_with_type(nw_interface_type_cellular)
        val usable = withTimeoutOrNull(1_500L) {
            suspendCancellableCoroutine { continuation ->
                nw_path_monitor_set_update_handler(monitor) { path ->
                    val status = nw_path_get_status(path)
                    if (continuation.isActive) continuation.resume(status == nw_path_status_satisfied || status == nw_path_status_satisfiable)
                }
                nw_path_monitor_set_queue(monitor, queue)
                nw_path_monitor_start(monitor)
            }
        } ?: false
        nw_path_monitor_cancel(monitor)
        PlatformLogger.i(TAG, "Mobile data available=$usable")
        return usable
    }

    /** The server really answers now. iOS needs a moment to send traffic over mobile data after a Wi-Fi change. */
    suspend fun reachesInternet(): Boolean {
        repeat(3) { attempt ->
            val answered = withTimeoutOrNull(4_000L) {
                try {
                    IosHttpTransport.execute(HttpRequest(method = "GET", url = IosProAccountPlatform.relayBaseUrl.trimEnd('/') + "/health")).statusCode > 0
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    PlatformLogger.w(TAG, "No internet on the glasses' Wi-Fi yet (try ${attempt + 1}): ${error.message}")
                    false
                }
            } ?: false
            if (answered) return true
            delay(1_000L)
        }
        return false
    }
}
