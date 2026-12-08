package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.ai.RelayEventStream
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSString
import platform.Foundation.NSURL
import platform.Foundation.NSURLResponse
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSURLSessionDataDelegateProtocol
import platform.Foundation.NSURLSessionDataTask
import platform.Foundation.NSURLSessionResponseAllow
import platform.Foundation.NSURLSessionResponseDisposition
import platform.Foundation.NSURLSessionTask
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.HTTPBody
import platform.Foundation.HTTPMethod
import platform.Foundation.dataTaskWithRequest
import platform.Foundation.dataUsingEncoding
import platform.Foundation.setValue
import platform.darwin.NSObject

/**
 * The iOS HTTP transport for the relay (Android: UrlConnectionHttpTransport over one pooled OkHttp client).
 *
 * - One shared [NSURLSession] keeps the TLS/HTTP/2 connection to the relay open between questions, and
 *   [IosRelayPrepare] opens it while the user is still speaking, so a question does not pay for the setup.
 * - Each request uses its own connect/read timeouts (the shared session's 60 s default cut Pro replies short).
 * - [executeStreaming] reads a `text/event-stream` reply line by line as it arrives (NSURLSession data delegate),
 *   so a Pro answer starts speaking with its first sentence, as on Android.
 */
@OptIn(ExperimentalForeignApi::class)
internal object IosHttpTransport : HttpTransport {
    private const val TAG = "IosHttpTransport"

    /** Plain requests (completion handler); the system pools its connections per host. */
    internal val session: NSURLSession by lazy {
        val config = NSURLSessionConfiguration.defaultSessionConfiguration
        config.HTTPMaximumConnectionsPerHost = 4
        config.waitsForConnectivity = false
        NSURLSession.sessionWithConfiguration(config)
    }

    /** Streamed requests go through one delegate session (callbacks on its own serial queue). */
    private val streamDelegate = StreamDelegate()
    private val streamSession: NSURLSession by lazy {
        val config = NSURLSessionConfiguration.defaultSessionConfiguration
        config.HTTPMaximumConnectionsPerHost = 4
        NSURLSession.sessionWithConfiguration(config, delegate = streamDelegate, delegateQueue = null)
    }

    override suspend fun execute(request: HttpRequest): HttpResponse {
        val nsRequest = buildRequest(request)
        return suspendCancellableCoroutine { cont ->
            val task = session.dataTaskWithRequest(nsRequest) { data, response, error ->
                if (error != null) {
                    DiagnosticEvents.warn(DiagnosticSubsystem.PRO, "HTTP request failed", requestFields(request))
                    cont.resumeWith(Result.failure(Exception(error.localizedDescription)))
                    return@dataTaskWithRequest
                }
                val http = response as? NSHTTPURLResponse
                val code = http?.statusCode?.toInt() ?: -1
                if (code !in 200..299) DiagnosticEvents.warn(DiagnosticSubsystem.PRO, "HTTP $code", requestFields(request))
                val bytes = data?.toKotlinBytes()
                cont.resumeWith(
                    Result.success(
                        HttpResponse(statusCode = code, headers = headersOf(http), body = bytes?.decodeToString().orEmpty(), bodyBytes = bytes),
                    ),
                )
            }
            cont.invokeOnCancellation { task.cancel() }
            task.resume()
        }
    }

    /** A successful `text/event-stream` reply goes to [onLine] as each line arrives; anything else comes back whole. */
    override suspend fun executeStreaming(request: HttpRequest, onLine: suspend (String) -> Unit): HttpResponse {
        val events = Channel<StreamEvent>(Channel.UNLIMITED)
        val task = streamSession.dataTaskWithRequest(buildRequest(request))
        streamDelegate.register(task, events)
        task.resume()
        var response: NSHTTPURLResponse? = null
        var streaming = false
        val pending = StringBuilder()
        val other = ArrayList<ByteArray>()
        // Bytes of a line split across chunks (a UTF-8 character may be split too).
        var carry = ByteArray(0)
        try {
            for (event in events) {
                when (event) {
                    is StreamEvent.Response -> {
                        response = event.response
                        val code = event.response?.statusCode?.toInt() ?: -1
                        val type = contentType(event.response)
                        streaming = code in 200..299 && type.trim().startsWith(RelayEventStream.CONTENT_TYPE, ignoreCase = true)
                        if (code !in 200..299) DiagnosticEvents.warn(DiagnosticSubsystem.PRO, "HTTP $code", requestFields(request))
                    }
                    is StreamEvent.Data -> if (streaming) {
                        val bytes = if (carry.isEmpty()) event.bytes else carry + event.bytes
                        var start = 0
                        for (i in bytes.indices) {
                            if (bytes[i] == '\n'.code.toByte()) {
                                pending.append(bytes.decodeToString(start, i))
                                onLine(pending.toString())
                                pending.clear()
                                start = i + 1
                            }
                        }
                        carry = if (start < bytes.size) bytes.copyOfRange(start, bytes.size) else ByteArray(0)
                    } else {
                        other += event.bytes
                    }
                    is StreamEvent.Done -> {
                        event.error?.let { error ->
                            DiagnosticEvents.warn(DiagnosticSubsystem.PRO, "HTTP stream failed", requestFields(request))
                            throw Exception(error.localizedDescription)
                        }
                        break
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            task.cancel()
            throw cancelled
        } finally {
            streamDelegate.unregister(task)
        }
        val code = response?.statusCode?.toInt() ?: -1
        val headers = headersOf(response)
        if (streaming) {
            if (carry.isNotEmpty()) onLine(pending.append(carry.decodeToString()).toString())
            return HttpResponse(statusCode = code, headers = headers, body = "")
        }
        val body = ByteArray(other.sumOf { it.size }).also { out ->
            var offset = 0
            other.forEach { chunk -> chunk.copyInto(out, offset); offset += chunk.size }
        }
        return HttpResponse(statusCode = code, headers = headers, body = body.decodeToString(), bodyBytes = body)
    }

    private fun buildRequest(request: HttpRequest): NSMutableURLRequest {
        val url = NSURL(string = request.url)
        val nsRequest = NSMutableURLRequest(url)
        nsRequest.HTTPMethod = request.method.uppercase()
        // NSURLRequest's timeout is the idle time between packets: the read timeout (connect is bounded by it too).
        nsRequest.setTimeoutInterval(maxOf(request.readTimeoutMs, request.connectTimeoutMs) / 1000.0)
        request.headers.forEach { (name, value) -> nsRequest.setValue(value, forHTTPHeaderField = name) }
        val body = request.body
        if (body != null) {
            @Suppress("CAST_NEVER_SUCCEEDS")
            nsRequest.HTTPBody = (body as NSString).dataUsingEncoding(NSUTF8StringEncoding)
        } else if (nsRequest.HTTPMethod in BODY_METHODS) {
            nsRequest.HTTPBody = ByteArray(0).toNSData()
        }
        return nsRequest
    }

    private fun headersOf(response: NSHTTPURLResponse?): Map<String, List<String>> =
        response?.allHeaderFields?.entries?.associate { (k, v) -> k.toString() to listOf(v.toString()) }.orEmpty()

    private fun contentType(response: NSHTTPURLResponse?): String =
        response?.allHeaderFields?.entries?.firstOrNull { it.key.toString().equals("Content-Type", ignoreCase = true) }?.value?.toString().orEmpty()

    /** Method, host and path only: queries and bodies can carry keys or user text. */
    private fun requestFields(request: HttpRequest): Map<String, String> {
        val url = NSURL(string = request.url)
        return mapOf("request" to "${request.method} ${url.host.orEmpty()}${url.path.orEmpty()}")
    }

    private val BODY_METHODS = setOf("POST", "PUT", "PATCH")

    private sealed interface StreamEvent {
        class Response(val response: NSHTTPURLResponse?) : StreamEvent
        class Data(val bytes: ByteArray) : StreamEvent
        class Done(val error: NSError?) : StreamEvent
    }

    /** Routes the stream session's callbacks to the channel of each task. */
    private class StreamDelegate : NSObject(), NSURLSessionDataDelegateProtocol {
        private val lock = kotlinx.atomicfu.locks.SynchronizedObject()
        private val channels = mutableMapOf<ULong, Channel<StreamEvent>>()

        fun register(task: NSURLSessionTask, channel: Channel<StreamEvent>) =
            kotlinx.atomicfu.locks.synchronized(lock) { channels[task.taskIdentifier] = channel }

        fun unregister(task: NSURLSessionTask) = kotlinx.atomicfu.locks.synchronized(lock) { channels.remove(task.taskIdentifier) }

        private fun channel(task: NSURLSessionTask): Channel<StreamEvent>? =
            kotlinx.atomicfu.locks.synchronized(lock) { channels[task.taskIdentifier] }

        @ObjCSignatureOverride
        override fun URLSession(
            session: NSURLSession,
            dataTask: NSURLSessionDataTask,
            didReceiveResponse: NSURLResponse,
            completionHandler: (NSURLSessionResponseDisposition) -> Unit,
        ) {
            channel(dataTask)?.trySend(StreamEvent.Response(didReceiveResponse as? NSHTTPURLResponse))
            completionHandler(NSURLSessionResponseAllow)
        }

        @ObjCSignatureOverride
        override fun URLSession(session: NSURLSession, dataTask: NSURLSessionDataTask, didReceiveData: NSData) {
            channel(dataTask)?.trySend(StreamEvent.Data(didReceiveData.toKotlinBytes()))
        }

        @ObjCSignatureOverride
        override fun URLSession(session: NSURLSession, task: NSURLSessionTask, didCompleteWithError: NSError?) {
            channel(task)?.let { channel ->
                channel.trySend(StreamEvent.Done(didCompleteWithError))
                channel.close()
            }
        }
    }
}
