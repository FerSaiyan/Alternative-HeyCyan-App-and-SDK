package com.fersaiyan.cyanbridge.shared.ota

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** HTTP for the shared update servers ([EyevueUpdateServer], [MoyoungUpdateServer]). */
object AndroidFirmwareHttp : FirmwareHttp, FirmwareJsonPost {
    override suspend fun get(url: String, headers: Map<String, String>, maxBytes: Long, onProgress: (Int?) -> Unit): FirmwareHttpReply =
        request(url, headers, body = null, maxBytes, onProgress)

    override suspend fun post(url: String, body: String, maxBytes: Long): FirmwareHttpReply =
        request(url, mapOf("Content-Type" to "application/json; charset=utf-8"), body.encodeToByteArray(), maxBytes) {}

    private suspend fun request(
        url: String,
        headers: Map<String, String>,
        body: ByteArray?,
        maxBytes: Long,
        onProgress: (Int?) -> Unit,
    ): FirmwareHttpReply = withContext(Dispatchers.IO) {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 20_000
            connection.readTimeout = 60_000
            connection.instanceFollowRedirects = false
            // Without this Android asks for gzip and hides the announced length of the file.
            connection.setRequestProperty("Accept-Encoding", "identity")
            headers.forEach(connection::setRequestProperty)
            if (body != null) {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.outputStream.use { it.write(body) }
            }
            val status = connection.responseCode
            val length = connection.contentLengthLong.takeIf { it > 0 }
            if ((length ?: 0) > maxBytes) throw IOException("The firmware download is unexpectedly large.")
            val out = ByteArrayOutputStream(length?.toInt() ?: (64 * 1024))
            var lastPercent = -1
            (if (status >= 400) connection.errorStream else connection.inputStream)?.use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    if (out.size() > maxBytes) throw IOException("The firmware download is unexpectedly large.")
                    val percent = length?.let { (out.size() * 100L / it).toInt().coerceAtMost(100) }
                    if (percent != lastPercent) {
                        lastPercent = percent ?: -1
                        onProgress(percent)
                    }
                }
            }
            val replied = connection.headerFields.orEmpty().filterKeys { it != null }.mapValues { it.value.joinToString(", ") }
            FirmwareHttpReply(status, replied, out.toByteArray())
        } finally {
            connection.disconnect()
        }
    }
}

object AndroidFirmwareDigests : FirmwareDigests {
    override fun md5(bytes: ByteArray): ByteArray = MessageDigest.getInstance("MD5").digest(bytes)
    override fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
}
