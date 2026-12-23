package com.fersaiyan.cyanbridge.shared.ota

import com.fersaiyan.cyanbridge.shared.devices.eyevue.UploadOutcome
import com.fersaiyan.cyanbridge.shared.media.rtsp.RtspSocket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One HTTP POST whose body is the file itself, written piece by piece so that the caller sees how much is out and can
 * stop before the last byte (Android: the upload in EyevueCameraFirmwareInstaller).
 */
object RawHttpUpload {
    suspend fun post(
        socket: RtspSocket,
        host: String,
        target: String,
        contentType: String,
        body: ByteArray,
        cancelRequested: () -> Boolean,
        onProgress: (sent: Long, total: Long) -> Unit,
    ): UploadOutcome {
        var sent = 0
        return try {
            val opened = withTimeoutOrNull(CONNECT_TIMEOUT_MS) { socket.connect(host, 80); true }
            if (opened != true) return UploadOutcome.Failed("no connection")
            socket.write(
                (
                    "POST $target HTTP/1.1\r\nHost: $host\r\nContent-Type: $contentType\r\n" +
                        "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                    ).encodeToByteArray(),
            )
            while (sent < body.size) {
                if (cancelRequested()) return UploadOutcome.Cancelled
                val end = minOf(sent + BLOCK_BYTES, body.size)
                val written = withTimeoutOrNull(WRITE_TIMEOUT_MS) { socket.write(body.copyOfRange(sent, end)); true }
                if (written != true) {
                    // The last block may have arrived all the same.
                    return if (end == body.size) UploadOutcome.SentNoReply else UploadOutcome.Failed("the glasses stopped reading")
                }
                sent = end
                onProgress(sent.toLong(), body.size.toLong())
            }
            val answer = withTimeoutOrNull(ANSWER_TIMEOUT_MS) { socket.read() }
            if (answer != null) UploadOutcome.Answered else UploadOutcome.SentNoReply
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (sent + BLOCK_BYTES >= body.size) UploadOutcome.SentNoReply else UploadOutcome.Failed(error.message ?: "connection lost")
        } finally {
            socket.close()
        }
    }

    const val BLOCK_BYTES = 16 * 1024
    private const val CONNECT_TIMEOUT_MS = 20_000L
    private const val WRITE_TIMEOUT_MS = 60_000L

    /** The camera chip answers only after it has written the image; its Bluetooth result is what counts. */
    private const val ANSWER_TIMEOUT_MS = 60_000L
}
