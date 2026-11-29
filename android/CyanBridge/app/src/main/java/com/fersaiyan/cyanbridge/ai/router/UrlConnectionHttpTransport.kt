package com.fersaiyan.cyanbridge.ai.router

import com.fersaiyan.cyanbridge.shared.ai.RelayEventStream
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.shared.platform.HttpRequest
import com.fersaiyan.cyanbridge.shared.platform.HttpResponse
import com.fersaiyan.cyanbridge.shared.platform.HttpTransport
import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * Blocking HTTP transport for the shared AI clients, with the per-request timeouts they ask for.
 * Like the clients it replaced, it runs on the caller's dispatcher.
 *
 * One pooled OkHttp client keeps the TLS connection to the relay open between questions, and
 * [RelayConnectionWarmer] opens it while the user is still speaking, so a question does not pay
 * for the connection setup. (The previous HttpURLConnection transport disconnected after every
 * request.) The object keeps its old name so callers stay unchanged.
 */
object UrlConnectionHttpTransport : HttpTransport {
    /** Shared pool; per-request timeouts come from [withTimeouts], which reuses this pool. */
    internal val client: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
        .build()

    override suspend fun execute(request: HttpRequest): HttpResponse {
        call(request).use { response ->
            return HttpResponse(statusCode = response.code, headers = emptyMap(), body = response.body?.string().orEmpty())
        }
    }

    /** A successful `text/event-stream` reply is read line by line as it arrives (relay streaming). */
    override suspend fun executeStreaming(request: HttpRequest, onLine: suspend (String) -> Unit): HttpResponse {
        call(request).use { response ->
            val code = response.code
            val contentType = response.header("Content-Type").orEmpty()
            val headers = if (contentType.isBlank()) emptyMap() else mapOf("Content-Type" to listOf(contentType))
            val body = response.body
            if (response.isSuccessful && body != null &&
                contentType.trim().startsWith(RelayEventStream.CONTENT_TYPE, ignoreCase = true)
            ) {
                body.charStream().buffered().use { reader ->
                    while (true) onLine(reader.readLine() ?: break)
                }
                return HttpResponse(statusCode = code, headers = headers, body = "")
            }
            return HttpResponse(statusCode = code, headers = headers, body = body?.string().orEmpty())
        }
    }

    private fun withTimeouts(request: HttpRequest): OkHttpClient = client.newBuilder()
        .connectTimeout(request.connectTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
        .readTimeout(request.readTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
        // Uploads (photos, recordings) get the read timeout too; OkHttp's 10 s default is short on mobile data.
        .writeTimeout(request.readTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
        .build()

    private fun call(request: HttpRequest): Response {
        val builder = Request.Builder().url(request.url)
        request.headers.forEach { (name, value) -> builder.header(name, value) }
        // No media type here: the caller's Content-Type header is sent as given.
        val body = request.body?.toByteArray(Charsets.UTF_8)?.toRequestBody(null)
            ?: if (request.method.uppercase() in BODY_METHODS) ByteArray(0).toRequestBody(null) else null
        builder.method(request.method, body)
        val response = try {
            withTimeouts(request).newCall(builder.build()).execute()
        } catch (error: IOException) {
            DiagnosticEvents.warn(DiagnosticSubsystem.PRO, "HTTP request failed", requestFields(request), error)
            throw error
        }
        if (!response.isSuccessful) {
            DiagnosticEvents.warn(DiagnosticSubsystem.PRO, "HTTP ${response.code}", requestFields(request))
        }
        return response
    }

    /** Methods OkHttp refuses without a body; the old transport sent an empty one. */
    private val BODY_METHODS = setOf("POST", "PUT", "PATCH")

    /** Method, host and path only: queries and bodies can carry keys or user text. */
    private fun requestFields(request: HttpRequest): Map<String, String> {
        val url = runCatching { java.net.URL(request.url) }.getOrNull()
        return mapOf("request" to "${request.method} ${url?.host.orEmpty()}${url?.path.orEmpty()}")
    }
}
