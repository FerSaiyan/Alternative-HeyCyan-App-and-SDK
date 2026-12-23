package com.fersaiyan.cyanbridge.shared.live.video

import com.fersaiyan.cyanbridge.shared.generated.resources.Res
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_live_video_local_network
import com.fersaiyan.cyanbridge.shared.media.rtsp.RtspException
import com.fersaiyan.cyanbridge.shared.media.rtsp.RtspSocket
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoException
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import kotlinx.atomicfu.atomic
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.getString
import platform.Network.NW_CONNECTION_DEFAULT_STREAM_CONTEXT
import platform.Network.nw_connection_cancel
import platform.Network.nw_connection_copy_current_path
import platform.Network.nw_connection_create
import platform.Network.nw_connection_receive
import platform.Network.nw_connection_send
import platform.Network.nw_connection_set_queue
import platform.Network.nw_connection_set_state_changed_handler
import platform.Network.nw_connection_start
import platform.Network.nw_connection_state_cancelled
import platform.Network.nw_connection_state_failed
import platform.Network.nw_connection_state_ready
import platform.Network.nw_connection_state_waiting
import platform.Network.nw_connection_t
import platform.Network.nw_endpoint_create_host
import platform.Network.nw_error_get_error_code
import platform.Network.nw_error_get_error_domain
import platform.Network.nw_error_t
import platform.Network.nw_interface_type_wifi
import platform.Network.nw_parameters_copy_default_protocol_stack
import platform.Network.nw_parameters_create
import platform.Network.nw_parameters_set_required_interface_type
import platform.Network.nw_path_get_unsatisfied_reason
import platform.Network.nw_path_unsatisfied_reason_local_network_denied
import platform.Network.nw_protocol_stack_set_transport_protocol
import platform.Network.nw_tcp_create_options
import platform.Network.nw_tcp_options_set_no_delay
import platform.darwin.dispatch_data_apply
import platform.darwin.dispatch_data_create
import platform.darwin.dispatch_data_get_size
import platform.darwin.dispatch_data_t
import platform.darwin.dispatch_queue_create
import platform.posix.memcpy
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * A TCP connection to the glasses over Network.framework. With [wifiOnly] it is tied to the Wi-Fi interface: the
 * glasses' network has no internet, so iOS may send everything else, this connection included, over mobile data.
 */
@OptIn(ExperimentalForeignApi::class)
internal class IosRtspSocket(private val wifiOnly: Boolean) : RtspSocket {
    private val queue = dispatch_queue_create("cyanbridge.live.rtsp", null)
    private val closed = atomic(false)
    private var connection: nw_connection_t = null

    override suspend fun connect(host: String, port: Int) {
        // Plain TCP is built from its parts: the "disable TLS" constant is compared by address, which Kotlin's block
        // conversion does not keep.
        val parameters = nw_parameters_create()
        val tcp = nw_tcp_create_options()
        nw_tcp_options_set_no_delay(tcp, true)
        nw_protocol_stack_set_transport_protocol(nw_parameters_copy_default_protocol_stack(parameters), tcp)
        if (wifiOnly) nw_parameters_set_required_interface_type(parameters, nw_interface_type_wifi)
        val opened = nw_connection_create(nw_endpoint_create_host(host, port.toString()), parameters)
        connection = opened
        nw_connection_set_queue(opened, queue)

        var waitingFor: String? = null
        var denied = false
        val ready = withTimeoutOrNull(CONNECT_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                nw_connection_set_state_changed_handler(opened) { state, error ->
                    when (state) {
                        nw_connection_state_ready -> if (continuation.isActive) continuation.resume(Unit)
                        // Not reachable yet, or iOS is still asking the user about the local network.
                        nw_connection_state_waiting -> {
                            waitingFor = describe(error)
                            denied = nw_path_get_unsatisfied_reason(nw_connection_copy_current_path(opened)) ==
                                nw_path_unsatisfied_reason_local_network_denied
                        }
                        nw_connection_state_failed, nw_connection_state_cancelled ->
                            if (continuation.isActive) {
                                continuation.resumeWithException(RtspException("Connection to $host:$port failed: ${describe(error)}"))
                            }
                        else -> Unit
                    }
                }
                nw_connection_start(opened)
            }
            true
        }
        if (ready == true) return
        PlatformLogger.w(TAG, "No connection to $host:$port (wifiOnly=$wifiOnly): waiting for ${waitingFor ?: "an answer"}, local network denied=$denied")
        if (denied) throw LiveVideoException(getString(Res.string.i18n_ios_live_video_local_network))
        throw RtspException("No connection to $host:$port: ${waitingFor ?: "no answer"}")
    }

    override suspend fun read(): ByteArray? = suspendCancellableCoroutine { continuation ->
        nw_connection_receive(connection, 1u, MAX_READ_BYTES) { content, _, isComplete, error ->
            if (!continuation.isActive) return@nw_connection_receive
            val bytes = content?.let(::copyBytes)
            when {
                bytes != null && bytes.isNotEmpty() -> continuation.resume(bytes)
                error != null -> continuation.resumeWithException(RtspException("Reading from the glasses failed: ${describe(error)}"))
                isComplete -> continuation.resume(null)
                else -> continuation.resume(ByteArray(0))
            }
        }
    }

    override suspend fun write(bytes: ByteArray) {
        // A null destructor makes the system copy the bytes.
        val content = bytes.usePinned { dispatch_data_create(it.addressOf(0), bytes.size.convert(), null, null) }
        suspendCancellableCoroutine { continuation ->
            nw_connection_send(connection, content, NW_CONNECTION_DEFAULT_STREAM_CONTEXT, true) { error ->
                if (!continuation.isActive) return@nw_connection_send
                if (error == null) continuation.resume(Unit)
                else continuation.resumeWithException(RtspException("Writing to the glasses failed: ${describe(error)}"))
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val open = connection ?: return
        // The handler refers to the connection; without it both would stay in memory.
        nw_connection_set_state_changed_handler(open, null)
        nw_connection_cancel(open)
    }

    private fun copyBytes(data: dispatch_data_t): ByteArray {
        val bytes = ByteArray(dispatch_data_get_size(data).toInt())
        if (bytes.isEmpty()) return bytes
        bytes.usePinned { target ->
            dispatch_data_apply(data) { _, offset, source, size ->
                memcpy(target.addressOf(offset.toInt()), source?.reinterpret<kotlinx.cinterop.ByteVar>(), size)
                true
            }
        }
        return bytes
    }

    private fun describe(error: nw_error_t): String =
        if (error == null) "no error given" else "error ${nw_error_get_error_domain(error)}/${nw_error_get_error_code(error)}"

    private companion object {
        const val TAG = "GlassesLiveVideo"
        /** Below RtspClient's own limit, so the reason for the wait reaches the log. */
        const val CONNECT_TIMEOUT_MS = 4_500L
        const val MAX_READ_BYTES = 65_536u
    }
}
