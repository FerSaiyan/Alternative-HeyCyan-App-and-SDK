package com.fersaiyan.cyanbridge.shared.ota

import com.fersaiyan.cyanbridge.shared.media.rtmp.IncomingConnection
import com.fersaiyan.cyanbridge.shared.media.rtmp.IncomingServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile

/** Serves one file to the glasses over plain HTTP (Android OtaHttpServer): the whole file for a GET of [path], else 404. */
class SingleFileServer(
    private val server: IncomingServer,
    private val url: String,
    private val file: ByteArray,
    private val scope: CoroutineScope,
    private val log: (String) -> Unit = {},
) {
    private val path = "/" + url.substringAfter("://").substringAfter('/')
    private var job: Job? = null

    @Volatile
    var state = ServedFirmware(url)
        private set

    fun start() {
        job = scope.launch {
            while (isActive) {
                // One after the other, like the glasses' downloader.
                val connection = try {
                    server.accept()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    log("The file server ended: ${error.message}")
                    return@launch
                }
                try {
                    serve(connection)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    log("The glasses' download broke off after ${state.sentBytes} bytes: ${error.message}")
                } finally {
                    connection.close()
                }
            }
        }
    }

    fun close() {
        job?.cancel()
        server.close()
    }

    private suspend fun serve(connection: IncomingConnection) {
        val request = StringBuilder()
        while ("\r\n\r\n" !in request) {
            check(request.length < MAX_REQUEST_CHARS) { "the request is too long" }
            request.append((connection.read() ?: return).decodeToString())
        }
        val line = request.lineSequence().first().split(' ')
        if (line.firstOrNull() != "GET" || line.getOrNull(1) != path) {
            log("Refused a request: ${line.firstOrNull()}")
            return connection.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".encodeToByteArray())
        }
        log("The glasses fetch the file (${file.size} bytes)")
        state = state.copy(requested = true, sentBytes = 0)
        connection.write(
            ("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: ${file.size}\r\nConnection: close\r\n\r\n").encodeToByteArray(),
        )
        var sent = 0
        while (sent < file.size) {
            val end = minOf(sent + BLOCK_BYTES, file.size)
            connection.write(file.copyOfRange(sent, end))
            sent = end
            state = state.copy(sentBytes = sent.toLong())
        }
        state = state.copy(complete = true)
        log("The glasses have the whole file")
    }

    private companion object {
        const val BLOCK_BYTES = 32 * 1024
        const val MAX_REQUEST_CHARS = 16 * 1024
    }
}
