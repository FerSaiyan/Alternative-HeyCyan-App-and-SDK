package com.fersaiyan.cyanbridge.shared.live

import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import com.fersaiyan.cyanbridge.shared.platform.toKotlinBytes
import com.fersaiyan.cyanbridge.shared.platform.toNSData
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSURL
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSURLSessionTask
import platform.Foundation.NSURLSessionWebSocketCloseCode
import platform.Foundation.NSURLSessionWebSocketCloseCodeInvalid
import platform.Foundation.NSURLSessionWebSocketDelegateProtocol
import platform.Foundation.NSURLSessionWebSocketMessage
import platform.Foundation.NSURLSessionWebSocketMessageTypeString
import platform.Foundation.NSURLSessionWebSocketTask
import platform.Foundation.setValue
import platform.darwin.DISPATCH_QUEUE_PRIORITY_DEFAULT
import platform.darwin.DISPATCH_TIME_NOW
import platform.darwin.NSObject
import platform.darwin.dispatch_after
import platform.darwin.dispatch_get_global_queue
import platform.darwin.dispatch_time

/** [LiveSocketFactory] over NSURLSessionWebSocketTask (iOS 13+). */
internal object IosLiveSocketFactory : LiveSocketFactory {
    override fun connect(request: LiveConnectRequest, listener: LiveSocketListener): LiveSocket =
        IosLiveWebSocket(request, listener).also { it.open() }
}

/**
 * One Live WebSocket (Android: OkHttp `newWebSocket` with a 20 s ping; here 10 s, see [REQUEST_TIMEOUT_S]). Each socket has its own
 * NSURLSession (its delegate receives open/close/failure) on a serial delegate queue, and is
 * invalidated when the socket ends, which releases the delegate.
 *
 * Mapping to [LiveSocketListener] (OkHttp semantics):
 * - `didOpenWithProtocol` → [LiveSocketListener.onOpen];
 * - every text frame, and binary frames decoded as UTF-8, → [LiveSocketListener.onMessage];
 * - the server's close frame → [LiveSocketListener.onClosed] with its code and reason;
 * - a refused upgrade or a transport error → [LiveSocketListener.onFailure] with the HTTP status
 *   (`task.response`). NSURLSession does not expose the body of a refused upgrade: body is null.
 * - [close] reports [LiveSocketListener.onClosed] itself (NSURLSession does not call the delegate
 *   for a close the client started); [cancel] reports nothing.
 */
@OptIn(ExperimentalForeignApi::class)
internal class IosLiveWebSocket(
    private val request: LiveConnectRequest,
    private val listener: LiveSocketListener,
) : LiveSocket {
    private val lock = SynchronizedObject()
    private var opened = false
    private var terminated = false
    private var queuedChars = 0L
    private val id = ++nextId
    private val session: NSURLSession
    private val task: NSURLSessionWebSocketTask

    init {
        val urlRequest = NSMutableURLRequest(NSURL(string = request.url))
        request.headers.forEach { (name, value) -> urlRequest.setValue(value, forHTTPHeaderField = name) }
        // Also an idle-receive limit on some iOS versions: the 10 s ping keeps data flowing while both sides are silent.
        urlRequest.setTimeoutInterval(REQUEST_TIMEOUT_S)
        val queue = NSOperationQueue().apply {
            maxConcurrentOperationCount = 1
            name = "GeminiLiveSocket$id"
        }
        session = NSURLSession.sessionWithConfiguration(
            NSURLSessionConfiguration.defaultSessionConfiguration,
            delegate = IosLiveSocketDelegate(this),
            delegateQueue = queue,
        )
        task = session.webSocketTaskWithRequest(urlRequest)
        task.maximumMessageSize = MAX_MESSAGE_BYTES
    }

    fun open() {
        PlatformLogger.i(TAG, "#$id connecting ${request.url.substringBefore('?')} headers=${request.headers.keys}")
        task.resume()
    }

    override fun send(text: String): Boolean {
        val size = text.length.toLong()
        synchronized(lock) {
            if (!opened || terminated) return false
            // OkHttp refuses sends past a 16 MiB queue; never let audio pile up behind a stalled link.
            if (queuedChars + size > MAX_QUEUED_CHARS) {
                PlatformLogger.w(TAG, "#$id send queue full ($queuedChars chars); frame dropped")
                return false
            }
            queuedChars += size
        }
        task.sendMessage(NSURLSessionWebSocketMessage(string = text)) { error ->
            synchronized(lock) { queuedChars -= size }
            if (error != null && !isTerminated()) PlatformLogger.w(TAG, "#$id send failed: ${error.localizedDescription}")
        }
        return true
    }

    override fun close(code: Int, reason: String) {
        if (!terminate()) return
        PlatformLogger.i(TAG, "#$id closing code=$code reason=$reason")
        task.cancelWithCloseCode(code.toLong(), reason = reason.encodeToByteArray().toNSData())
        session.finishTasksAndInvalidate()
        listener.onClosed(code, reason)
    }

    override fun cancel() {
        if (!terminate()) return
        PlatformLogger.i(TAG, "#$id cancelled")
        task.cancel()
        session.invalidateAndCancel()
    }

    private fun isTerminated(): Boolean = synchronized(lock) { terminated }

    /** True for the first terminal event only. */
    private fun terminate(): Boolean = synchronized(lock) {
        if (terminated) false else {
            terminated = true
            true
        }
    }

    internal fun onDidOpen(protocol: String?) {
        synchronized(lock) {
            if (terminated) return
            opened = true
        }
        PlatformLogger.i(TAG, "#$id open protocol=${protocol ?: "none"}")
        listener.onOpen()
        receiveNext()
        schedulePing()
    }

    internal fun onDidClose(code: NSURLSessionWebSocketCloseCode, reason: NSData?) {
        if (!terminate()) return
        val text = reason?.toKotlinBytes()?.decodeToString().orEmpty()
        PlatformLogger.w(TAG, "#$id closed by server code=$code reason=${text.take(120)}")
        session.finishTasksAndInvalidate()
        listener.onClosed(code.toInt(), text)
    }

    internal fun onDidComplete(error: NSError?) {
        val closeCode = task.closeCode
        if (closeCode != NSURLSessionWebSocketCloseCodeInvalid) {
            onDidClose(closeCode, task.closeReason)
            return
        }
        if (!terminate()) return
        val status = (task.response as? NSHTTPURLResponse)?.statusCode?.toInt()
        val message = error?.let { "${it.localizedDescription} (${it.domain} ${it.code})" } ?: "connection ended"
        PlatformLogger.w(TAG, "#$id failed http=${status ?: "none"} $message")
        session.invalidateAndCancel()
        listener.onFailure(status, message, null)
    }

    private fun receiveNext() {
        task.receiveMessageWithCompletionHandler { message, error ->
            if (error != null || message == null) {
                // The delegate reports how the socket ended; a receive error alone may precede it.
                if (!isTerminated()) {
                    PlatformLogger.d(TAG, "#$id receive ended: ${error?.localizedDescription}")
                    afterDelay(RECEIVE_ERROR_GRACE_MS) { onDidComplete(error) }
                }
                return@receiveMessageWithCompletionHandler
            }
            val text = if (message.type == NSURLSessionWebSocketMessageTypeString) {
                message.string
            } else {
                // Google's direct endpoint can send UTF-8 JSON in binary frames.
                message.data?.toKotlinBytes()?.decodeToString()
            }
            if (isTerminated()) return@receiveMessageWithCompletionHandler
            if (text != null) listener.onMessage(text)
            receiveNext()
        }
    }

    private fun schedulePing() {
        afterDelay(PING_INTERVAL_MS) {
            if (isTerminated()) return@afterDelay
            task.sendPingWithPongReceiveHandler { error ->
                if (error != null && !isTerminated()) PlatformLogger.w(TAG, "#$id ping failed: ${error.localizedDescription}")
            }
            schedulePing()
        }
    }

    private fun afterDelay(delayMs: Long, block: () -> Unit) {
        dispatch_after(
            dispatch_time(DISPATCH_TIME_NOW, delayMs * 1_000_000L),
            dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT.toLong(), 0u),
            block,
        )
    }

    private companion object {
        const val TAG = "GeminiLiveSocket"
        const val REQUEST_TIMEOUT_S = 30.0
        const val MAX_MESSAGE_BYTES = 16L * 1024L * 1024L
        const val MAX_QUEUED_CHARS = 16L * 1024L * 1024L
        const val PING_INTERVAL_MS = 10_000L
        const val RECEIVE_ERROR_GRACE_MS = 1_000L
        var nextId = 0
    }
}

/** NSURLSession keeps its delegate strongly until the session is invalidated. */
@OptIn(ExperimentalForeignApi::class)
private class IosLiveSocketDelegate(private val socket: IosLiveWebSocket) : NSObject(), NSURLSessionWebSocketDelegateProtocol {
    override fun URLSession(session: NSURLSession, webSocketTask: NSURLSessionWebSocketTask, didOpenWithProtocol: String?) {
        socket.onDidOpen(didOpenWithProtocol)
    }

    override fun URLSession(
        session: NSURLSession,
        webSocketTask: NSURLSessionWebSocketTask,
        didCloseWithCode: NSURLSessionWebSocketCloseCode,
        reason: NSData?,
    ) {
        socket.onDidClose(didCloseWithCode, reason)
    }

    override fun URLSession(session: NSURLSession, task: NSURLSessionTask, didCompleteWithError: NSError?) {
        socket.onDidComplete(didCompleteWithError)
    }
}
