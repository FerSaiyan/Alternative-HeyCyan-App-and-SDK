package com.fersaiyan.cyanbridge.ota.family

import com.fersaiyan.cyanbridge.shared.devices.firmware.EyevueOfficialFirmware
import com.fersaiyan.cyanbridge.shared.devices.firmware.EyevueOtaOffer
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** HTTP for [EyevueOfficialFirmware]: the anonymous version check and the verified download. */
internal object EyevueOfficialClient {
    private const val MAX_IMAGE_BYTES = 8L * 1024 * 1024

    /** The newer BLE firmware the vendor offers for [modelCode] at [version], or null when up to date. */
    fun check(modelCode: String, version: String): EyevueOtaOffer? {
        var lastError: IOException? = null
        for (host in EyevueOfficialFirmware.HOSTS) {
            val url = EyevueOfficialFirmware.checkUrl(host, modelCode, version)
                ?: throw IllegalArgumentException("The glasses reported an unexpected model or version ($modelCode $version).")
            val conn = URL(url).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 15_000
                conn.readTimeout = 20_000
                conn.setRequestProperty("Accept", "application/json")
                val status = conn.responseCode
                if (status != HttpURLConnection.HTTP_OK) {
                    lastError = IOException("HTTP $status from ${URL(host).host}")
                    continue
                }
                val body = conn.inputStream.use { it.readBytes().decodeToString() }
                return EyevueOfficialFirmware.parseOffer(body, modelCode, version)
            } catch (error: IOException) {
                lastError = error
            } finally {
                conn.disconnect()
            }
        }
        throw IOException("Could not reach the EyeVue update server (${lastError?.message ?: "no answer"}).")
    }

    /** Downloads the offer's BLE image and verifies size, MD5 and (for mirrored versions) sha256. */
    fun download(offer: EyevueOtaOffer, onProgress: (Int?) -> Unit): ByteArray {
        require(EyevueOfficialFirmware.isAllowedDownload(offer.bleUrl)) { "Unexpected firmware download address." }
        return OfficialFirmwareDownload.get(
            offer.bleUrl,
            MAX_IMAGE_BYTES,
            expected = { conn, length ->
                EyevueOfficialFirmware.expectation(
                    offer,
                    contentLength = length,
                    contentMd5Base64 = conn.getHeaderField("Content-MD5"),
                    etag = conn.getHeaderField("ETag"),
                )
            },
            onProgress = onProgress,
        )
    }
}
