package com.fersaiyan.cyanbridge.ota.family

import com.fersaiyan.cyanbridge.shared.devices.firmware.DownloadExpectation
import com.fersaiyan.cyanbridge.shared.devices.firmware.EyevueOfficialFirmware
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** Downloads a vendor's firmware image and checks it against what the vendor said about it. */
internal object OfficialFirmwareDownload {
    fun get(
        url: String,
        maxBytes: Long,
        expected: (HttpURLConnection, contentLength: Long?) -> DownloadExpectation,
        onProgress: (Int?) -> Unit,
    ): ByteArray {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 20_000
            conn.readTimeout = 60_000
            conn.instanceFollowRedirects = false
            val status = conn.responseCode
            if (status != HttpURLConnection.HTTP_OK) throw IOException("The firmware download failed (HTTP $status).")
            val length = conn.contentLengthLong.takeIf { it > 0 }
            if (length != null && length > maxBytes) throw IOException("The firmware download is unexpectedly large.")
            val expectation = expected(conn, length)
            val md5 = MessageDigest.getInstance("MD5")
            val sha256 = MessageDigest.getInstance("SHA-256")
            val out = ByteArrayOutputStream(length?.toInt() ?: 2 * 1024 * 1024)
            var lastPercent = -1
            conn.inputStream.use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    md5.update(buffer, 0, n)
                    sha256.update(buffer, 0, n)
                    out.write(buffer, 0, n)
                    if (out.size() > maxBytes) throw IOException("The firmware download is unexpectedly large.")
                    val percent = length?.let { (out.size() * 100L / it).toInt() }
                    if (percent != lastPercent) {
                        lastPercent = percent ?: -1
                        onProgress(percent)
                    }
                }
            }
            val bytes = out.toByteArray()
            EyevueOfficialFirmware.verifyDownload(expectation, bytes.size.toLong(), md5.digest().toHex(), sha256.digest().toHex())
                ?.let { throw IOException(it) }
            return bytes
        } finally {
            conn.disconnect()
        }
    }

    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }
}
