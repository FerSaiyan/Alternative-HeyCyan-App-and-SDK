package com.fersaiyan.cyanbridge.shared.platform

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.value
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileSize
import platform.Foundation.NSLock
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSNumber
import platform.Foundation.NSString
import platform.Foundation.NSURL
import platform.Foundation.NSURLRequestReloadIgnoringLocalCacheData
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSURLSessionDownloadDelegateProtocol
import platform.Foundation.NSURLSessionDownloadTask
import platform.Foundation.NSURLSessionTask
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.HTTPBody
import platform.Foundation.HTTPMethod
import platform.Foundation.allHTTPHeaderFields
import platform.Foundation.dataTaskWithRequest
import platform.Foundation.dataUsingEncoding
import platform.Foundation.downloadTaskWithRequest
import platform.Foundation.setValue
import platform.darwin.NSObject

@OptIn(ExperimentalForeignApi::class)
actual class PlatformHttpClient actual constructor() {

    actual suspend fun get(url: String, headers: Map<String, String>): HttpResponse {
        val request = NSMutableURLRequest(NSURL(string = url))
        request.HTTPMethod = "GET"
        headers.forEach { (k, v) -> request.setValue(v, forHTTPHeaderField = k) }
        return executeRequest(request)
    }

    actual suspend fun post(url: String, body: String, headers: Map<String, String>): HttpResponse {
        val request = NSMutableURLRequest(NSURL(string = url))
        request.HTTPMethod = "POST"
        request.HTTPBody = (body as NSString).dataUsingEncoding(NSUTF8StringEncoding)
        headers.forEach { (k, v) -> request.setValue(v, forHTTPHeaderField = k) }
        if (!headers.containsKey("Content-Type")) {
            request.setValue("application/json; charset=UTF-8", forHTTPHeaderField = "Content-Type")
        }
        return executeRequest(request)
    }

    actual suspend fun postMultipart(
        url: String,
        parts: Map<String, String>,
        files: Map<String, ByteArray>,
        headers: Map<String, String>,
    ): HttpResponse {
        val boundary = "----CyanBridgeBoundary${platform.Foundation.NSDate().timeIntervalSinceReferenceDate.toLong()}"
        val request = NSMutableURLRequest(NSURL(string = url))
        request.HTTPMethod = "POST"
        request.setValue("multipart/form-data; boundary=$boundary", forHTTPHeaderField = "Content-Type")
        headers.forEach { (k, v) -> request.setValue(v, forHTTPHeaderField = k) }

        val chunks = mutableListOf<ByteArray>()
        fun appendText(value: String) {
            chunks += value.encodeToByteArray()
        }

        parts.forEach { (name, value) ->
            appendText("--$boundary\r\n")
            appendText("Content-Disposition: form-data; name=\"$name\"\r\n\r\n")
            appendText("$value\r\n")
        }
        files.forEach { (name, data) ->
            appendText("--$boundary\r\n")
            appendText("Content-Disposition: form-data; name=\"$name\"; filename=\"$name\"\r\n")
            appendText("Content-Type: application/octet-stream\r\n\r\n")
            chunks += data.copyOf()
            appendText("\r\n")
        }
        appendText("--$boundary--\r\n")
        val body = ByteArray(chunks.sumOf { it.size })
        var offset = 0
        chunks.forEach { chunk ->
            chunk.copyInto(body, destinationOffset = offset)
            offset += chunk.size
        }
        request.HTTPBody = body.toIosNSData()
        return executeRequest(request)
    }

    actual suspend fun download(
        url: String,
        destinationPath: String,
        headers: Map<String, String>,
        onProgress: ((bytesReceived: Long, totalBytes: Long?) -> Unit)?,
    ): HttpResponse {
        val request = NSMutableURLRequest(NSURL(string = url))
        request.HTTPMethod = "GET"
        headers.forEach { (k, v) -> request.setValue(v, forHTTPHeaderField = k) }
        return IosFileDownloads.download(request, destinationPath, onProgress)
    }

    actual fun close() {}

    private suspend fun executeRequest(request: NSMutableURLRequest): HttpResponse = suspendCancellableCoroutine { cont ->
        val session = NSURLSession.sharedSession()
        val task = session.dataTaskWithRequest(request) { data, response, error ->
            if (error != null) {
                cont.resumeWith(Result.failure(Exception(error.localizedDescription)))
                return@dataTaskWithRequest
            }
            val httpResponse = response as? NSHTTPURLResponse
            val statusCode = httpResponse?.statusCode?.toInt() ?: -1
            val headerMap = httpResponse?.allHeaderFields?.mapKeys { it.key.toString() }
                ?.mapValues { listOf(it.value.toString()) } ?: emptyMap()
            val bytes = data?.toByteArray()
            // Photos and videos are only read as bytes: decoding them as text doubled their memory.
            val body = if (isBinaryMedia(httpResponse?.MIMEType)) "" else bytes?.decodeToString().orEmpty()

            cont.resumeWith(Result.success(
                HttpResponse(
                    statusCode = statusCode,
                    headers = headerMap,
                    body = body,
                    bodyBytes = bytes,
                )
            ))
        }
        cont.invokeOnCancellation { task.cancel() }
        task.resume()
    }
}

private fun isBinaryMedia(mimeType: String?): Boolean =
    mimeType != null && (mimeType.startsWith("image/") || mimeType.startsWith("video/") || mimeType.startsWith("audio/"))

/**
 * File downloads written to disk as they arrive (NSURLSession download tasks), so a long video never has to fit in
 * memory. iOS writes a temporary file; it is moved to the destination only when it is complete, and removed by iOS
 * after an error, a cancellation or a refused request, so a partial file never appears at the destination.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private object IosFileDownloads {
    private class Pending(
        val destinationPath: String,
        val onProgress: ((Long, Long?) -> Unit)?,
        val continuation: CancellableContinuation<HttpResponse>,
    )

    private val lock = NSLock()
    private val pending = mutableMapOf<ULong, Pending>()
    private val delegate = Delegate()
    private val session: NSURLSession by lazy {
        NSURLSession.sessionWithConfiguration(
            NSURLSessionConfiguration.defaultSessionConfiguration.apply {
                // Glasses files change under the same name, and a cached video would fill the cache.
                requestCachePolicy = NSURLRequestReloadIgnoringLocalCacheData
                URLCache = null
            },
            delegate = delegate,
            delegateQueue = null,
        )
    }

    suspend fun download(
        request: NSMutableURLRequest,
        destinationPath: String,
        onProgress: ((Long, Long?) -> Unit)?,
    ): HttpResponse = suspendCancellableCoroutine { continuation ->
        val task = session.downloadTaskWithRequest(request)
        val id = task.taskIdentifier
        locked { pending[id] = Pending(destinationPath, onProgress, continuation) }
        continuation.invokeOnCancellation {
            take(id)
            task.cancel()
        }
        task.resume()
    }

    private fun take(id: ULong): Pending? = locked { pending.remove(id) }

    private fun <T> locked(block: () -> T): T {
        lock.lock()
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }

    /** Moves the finished temporary file, which iOS deletes when the delegate call returns. */
    private fun store(task: NSURLSessionDownloadTask, file: NSURL, destinationPath: String): HttpResponse {
        val http = task.response as? NSHTTPURLResponse
        val status = http?.statusCode?.toInt() ?: -1
        val headers = http?.allHeaderFields?.mapKeys { it.key.toString() }?.mapValues { listOf(it.value.toString()) }.orEmpty()
        if (status !in 200..299) return HttpResponse(statusCode = status, headers = headers, body = "")

        val files = NSFileManager.defaultManager
        val source = checkNotNull(file.path) { "The downloaded file has no path" }
        val size = (files.attributesOfItemAtPath(source, null)?.get(NSFileSize) as? NSNumber)?.longLongValue ?: 0L
        val encoded = headers.any { (name, value) ->
            name.equals("Content-Encoding", ignoreCase = true) && value.none { it.equals("identity", ignoreCase = true) }
        }
        checkDownloadComplete(size, expected = http?.expectedContentLength, encoded = encoded)
        if (files.fileExistsAtPath(destinationPath)) files.removeItemAtPath(destinationPath, null)
        val problem = memScoped {
            val error = alloc<ObjCObjectVar<NSError?>>()
            if (files.moveItemAtPath(source, destinationPath, error.ptr)) null else error.value?.localizedDescription ?: "unknown error"
        }
        check(problem == null) { "Unable to store downloaded file at $destinationPath: $problem" }
        return HttpResponse(statusCode = status, headers = headers, body = "", downloadedFileSize = size)
    }

    private class Delegate : NSObject(), NSURLSessionDownloadDelegateProtocol {
        override fun URLSession(session: NSURLSession, downloadTask: NSURLSessionDownloadTask, didFinishDownloadingToURL: NSURL) {
            val download = take(downloadTask.taskIdentifier) ?: return
            val result = runCatching { store(downloadTask, didFinishDownloadingToURL, download.destinationPath) }
            result.getOrNull()?.downloadedFileSize?.let { size -> runCatching { download.onProgress?.invoke(size, size) } }
            download.continuation.resumeWith(result)
        }

        override fun URLSession(
            session: NSURLSession,
            downloadTask: NSURLSessionDownloadTask,
            didWriteData: Long,
            totalBytesWritten: Long,
            totalBytesExpectedToWrite: Long,
        ) {
            val onProgress = locked { pending[downloadTask.taskIdentifier]?.onProgress } ?: return
            runCatching { onProgress(totalBytesWritten, totalBytesExpectedToWrite.takeIf { it > 0L }) }
        }

        override fun URLSession(session: NSURLSession, task: NSURLSessionTask, didCompleteWithError: NSError?) {
            // After a finished file the entry is gone; this is the error path (lost connection, timeout, short body).
            val download = take(task.taskIdentifier) ?: return
            download.continuation.resumeWith(
                Result.failure(Exception(didCompleteWithError?.localizedDescription ?: "The download ended without a file")),
            )
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun NSData.toByteArray(): ByteArray? {
    if (length == 0uL) return ByteArray(0)
    val ptr = this.bytes ?: return null
    return ptr.readBytes(length.toInt())
}
