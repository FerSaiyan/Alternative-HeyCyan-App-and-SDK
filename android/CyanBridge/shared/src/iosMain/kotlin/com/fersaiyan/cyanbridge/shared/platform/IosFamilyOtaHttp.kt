package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.ota.FirmwareDigests
import com.fersaiyan.cyanbridge.shared.ota.FirmwareHttp
import com.fersaiyan.cyanbridge.shared.ota.FirmwareHttpReply
import com.fersaiyan.cyanbridge.shared.ota.FirmwareJsonPost
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CompletableDeferred
import platform.CoreCrypto.CC_MD5
import platform.CoreCrypto.CC_MD5_DIGEST_LENGTH
import platform.CoreCrypto.CC_SHA256
import platform.CoreCrypto.CC_SHA256_DIGEST_LENGTH
import platform.Foundation.HTTPBody
import platform.Foundation.HTTPMethod
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSURL
import platform.Foundation.NSURLRequest
import platform.Foundation.NSURLResponse
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSURLSessionDataDelegateProtocol
import platform.Foundation.NSURLSessionDataTask
import platform.Foundation.NSURLSessionResponseAllow
import platform.Foundation.NSURLSessionResponseCancel
import platform.Foundation.NSURLSessionResponseDisposition
import platform.Foundation.NSURLSessionTask
import platform.Foundation.setValue
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

/** One session per request, so nothing (cookies, redirects, cache) carries over. */
@OptIn(ExperimentalForeignApi::class)
internal object IosFamilyOtaHttp : FirmwareHttp, FirmwareJsonPost {
    override suspend fun get(url: String, headers: Map<String, String>, maxBytes: Long, onProgress: (Int?) -> Unit): FirmwareHttpReply =
        request(url, headers, body = null, maxBytes, onProgress)

    override suspend fun post(url: String, body: String, maxBytes: Long): FirmwareHttpReply =
        request(url, mapOf("Content-Type" to "application/json; charset=utf-8"), body, maxBytes) {}

    private suspend fun request(
        url: String,
        headers: Map<String, String>,
        body: String?,
        maxBytes: Long,
        onProgress: (Int?) -> Unit,
    ): FirmwareHttpReply {
        val request = NSMutableURLRequest(NSURL(string = url))
        request.HTTPMethod = if (body == null) "GET" else "POST"
        if (body != null) request.HTTPBody = body.encodeToByteArray().toNSData()
        request.setTimeoutInterval(60.0)
        // Without this iOS asks for gzip, and the announced length would not be the file's.
        request.setValue("identity", forHTTPHeaderField = "Accept-Encoding")
        headers.forEach { (name, value) -> request.setValue(value, forHTTPHeaderField = name) }
        val delegate = Delegate(maxBytes) { percent -> dispatch_async(dispatch_get_main_queue()) { onProgress(percent) } }
        val session = NSURLSession.sessionWithConfiguration(NSURLSessionConfiguration.ephemeralSessionConfiguration, delegate, delegateQueue = null)
        try {
            session.dataTaskWithRequest(request).resume()
            return delegate.reply.await()
        } finally {
            session.invalidateAndCancel()
        }
    }

    private class Delegate(private val maxBytes: Long, private val onProgress: (Int?) -> Unit) :
        NSObject(), NSURLSessionDataDelegateProtocol {
        val reply = CompletableDeferred<FirmwareHttpReply>()
        private val chunks = ArrayList<ByteArray>()
        private var received = 0L
        private var expected: Long? = null
        private var lastPercent: Int? = null

        /** A redirect is an answer, never followed: it could carry the account token or name another server. */
        @ObjCSignatureOverride
        override fun URLSession(
            session: NSURLSession,
            task: NSURLSessionTask,
            willPerformHTTPRedirection: NSHTTPURLResponse,
            newRequest: NSURLRequest,
            completionHandler: (NSURLRequest?) -> Unit,
        ) = completionHandler(null)

        @ObjCSignatureOverride
        override fun URLSession(
            session: NSURLSession,
            dataTask: NSURLSessionDataTask,
            didReceiveResponse: NSURLResponse,
            completionHandler: (NSURLSessionResponseDisposition) -> Unit,
        ) {
            expected = didReceiveResponse.expectedContentLength.takeIf { it > 0 }
            if ((expected ?: 0) > maxBytes) {
                tooLarge()
                completionHandler(NSURLSessionResponseCancel)
            } else {
                completionHandler(NSURLSessionResponseAllow)
            }
        }

        @ObjCSignatureOverride
        override fun URLSession(session: NSURLSession, dataTask: NSURLSessionDataTask, didReceiveData: NSData) {
            chunks += didReceiveData.toKotlinBytes()
            received += didReceiveData.length.toLong()
            if (received > maxBytes) {
                tooLarge()
                dataTask.cancel()
                return
            }
            val percent = expected?.let { (received * 100 / it).toInt().coerceAtMost(100) }
            if (percent != lastPercent) {
                lastPercent = percent
                onProgress(percent)
            }
        }

        @ObjCSignatureOverride
        override fun URLSession(session: NSURLSession, task: NSURLSessionTask, didCompleteWithError: NSError?) {
            if (didCompleteWithError != null) {
                reply.completeExceptionally(IllegalStateException(didCompleteWithError.localizedDescription))
                return
            }
            val response = task.response as? NSHTTPURLResponse
            val body = ByteArray(chunks.sumOf { it.size })
            var offset = 0
            chunks.forEach { chunk ->
                chunk.copyInto(body, offset)
                offset += chunk.size
            }
            val headers = response?.allHeaderFields?.entries?.associate { (name, value) -> name.toString() to value.toString() }.orEmpty()
            reply.complete(FirmwareHttpReply(response?.statusCode?.toInt() ?: -1, headers, body))
        }

        private fun tooLarge() {
            reply.completeExceptionally(IllegalStateException("The firmware download is unexpectedly large."))
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
internal object IosFamilyOtaDigests : FirmwareDigests {
    override fun md5(bytes: ByteArray): ByteArray = digest(CC_MD5_DIGEST_LENGTH) { out -> bytes.pinned { CC_MD5(it, bytes.size.toUInt(), out) } }

    override fun sha256(bytes: ByteArray): ByteArray =
        digest(CC_SHA256_DIGEST_LENGTH) { out -> bytes.pinned { CC_SHA256(it, bytes.size.toUInt(), out) } }

    private fun digest(length: Int, fill: (CPointer<UByteVar>) -> Unit): ByteArray =
        ByteArray(length).also { out -> out.usePinned { fill(it.addressOf(0).reinterpret()) } }

    private fun ByteArray.pinned(block: (CPointer<UByteVar>?) -> Unit) =
        if (isEmpty()) block(null) else usePinned { block(it.addressOf(0).reinterpret()) }
}
