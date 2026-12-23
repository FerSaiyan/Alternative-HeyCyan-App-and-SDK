package com.fersaiyan.cyanbridge.ota

import android.content.Context
import android.net.Uri
import android.util.Log
import com.fersaiyan.cyanbridge.agent.ProSubscriptionServerPrefs
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/*
 * CyanBridge's own Bluetooth firmware for HeyCyan glasses. The server decides which units qualify
 * (`GET /api/firmware/cyanbridge-line`); the app offers the update once per connection and installs
 * it over the Bluetooth-only OTA path. No sign-in is needed.
 */

/**
 * Parses the server reply for [installed]. An offer is accepted only when it names this exact
 * hardware and installed build, a safe `.bin` file name, a SHA-256 and a plausible size, and (when
 * [requireDownloadUrl]) an HTTPS download URL.
 */
internal fun parseCyanBridgeLineResponse(
    statusCode: Int,
    body: String,
    installed: BleFirmwareIdentity,
    requireDownloadUrl: Boolean,
    debugBuild: Boolean = com.fersaiyan.cyanbridge.BuildConfig.DEBUG,
): CyanBridgeLineLookup = parseCyanBridgeLineReply(statusCode, body, installed, requireDownloadUrl) { url ->
    isAllowedDownloadUrl(url, debugBuild)
}

private fun isAllowedDownloadUrl(url: String, debugBuild: Boolean): Boolean {
    val parsed = runCatching { URL(url) }.getOrNull() ?: return false
    if (parsed.host.isNullOrBlank()) return false
    return parsed.protocol.equals("https", ignoreCase = true) || allowsDebugLocalHttp(url, debugBuild)
}

/** True when [file] is exactly the image the server described (size first, then SHA-256). */
internal fun isExpectedFirmwareImage(file: File, sha256: String, sizeBytes: Long): Boolean =
    file.isFile && file.length() == sizeBytes && isSha256Hex(sha256) &&
        firmwareSha256Hex(file).equals(sha256, ignoreCase = true)

/** HTTP client for the offer endpoint. Sends the relay token when there is one; works without it. */
internal class CyanBridgeLineClient(private val context: Context) {

    fun check(installed: BleFirmwareIdentity): CyanBridgeLineLookup = request(installed, download = false)

    /** Downloads and verifies the image into [outputDir], or returns null. */
    fun download(installed: BleFirmwareIdentity, outputDir: File): File? {
        val lookup = request(installed, download = true)
        if (lookup !is CyanBridgeLineLookup.Available) {
            Log.w(TAG, "Download request not usable: ${lookup.summary()}")
            return null
        }
        val offer = lookup.offer
        val file = FirmwareClient(context).downloadFirmware(
            downloadUrl = offer.downloadUrl ?: return null,
            filename = offer.filename,
            outputDir = outputDir,
            expectedSha256 = offer.sha256,
            expectedSizeBytes = offer.sizeBytes,
        ) ?: return null
        if (!isExpectedFirmwareImage(file, offer.sha256, offer.sizeBytes)) {
            Log.e(TAG, "Downloaded image does not match the offer; discarding")
            file.delete()
            return null
        }
        return file
    }

    private fun request(installed: BleFirmwareIdentity, download: Boolean): CyanBridgeLineLookup {
        if (!installed.isComplete()) return CyanBridgeLineLookup.Failed("incomplete device info")
        val base = firmwareRelayBaseUrl(context).trimEnd('/')
        if (!base.startsWith("https://", ignoreCase = true) && !allowsDebugLocalHttp(base)) {
            return CyanBridgeLineLookup.Failed("relay is not HTTPS")
        }
        val url = Uri.parse("$base/api/firmware/cyanbridge-line").buildUpon()
            .appendQueryParameter("bleHardwareVersion", installed.hardwareVersion)
            .appendQueryParameter("bleFirmwareVersion", installed.firmwareVersion)
            .apply { if (download) appendQueryParameter("download", "1") }
            .build().toString()
        val token = runCatching { ProSubscriptionServerPrefs.getApiToken(context) }.getOrDefault("")
        return try {
            val conn = URL(url).openConnection() as HttpURLConnection
            try {
                conn.requestMethod = "GET"
                conn.setRequestProperty("Accept", "application/json")
                // The token is optional; never log it.
                if (token.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer $token")
                conn.connectTimeout = 15_000
                conn.readTimeout = 30_000
                conn.instanceFollowRedirects = false
                val status = conn.responseCode
                val stream = if (status in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                parseCyanBridgeLineResponse(status, body, installed, requireDownloadUrl = download)
                    .also { Log.i(TAG, "lookup hw=${installed.hardwareVersion} fw=${installed.firmwareVersion}: ${it.summary()}") }
            } finally {
                conn.disconnect()
            }
        } catch (error: Exception) {
            Log.w(TAG, "Firmware offer request failed: ${error.javaClass.simpleName}")
            CyanBridgeLineLookup.Failed(error.javaClass.simpleName)
        }
    }

    private companion object {
        const val TAG = "CyanBridgeLine"
    }
}
