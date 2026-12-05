package com.fersaiyan.cyanbridge.ota

import android.content.Context
import android.net.Uri
import android.util.Log
import com.fersaiyan.cyanbridge.agent.ProSubscriptionServerPrefs
import com.fersaiyan.cyanbridge.glasses.offlineauth.OfflineUnlockResult
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/*
 * CyanBridge's own Bluetooth firmware for HeyCyan glasses. The server decides which units qualify
 * (`GET /api/firmware/cyanbridge-line`); the app offers the update once per connection and installs
 * it over the Bluetooth-only OTA path. No sign-in is needed.
 */

/** The Bluetooth identity the glasses report, from one device-info read. */
internal data class BleFirmwareIdentity(val hardwareVersion: String, val firmwareVersion: String) {
    fun isComplete(): Boolean = hardwareVersion.isNotBlank() && firmwareVersion.isNotBlank()
}

/** A server offer for one exact installed build. [downloadUrl] is set only on download requests. */
internal data class CyanBridgeLineOffer(
    val hardwareVersion: String,
    val baseFirmwareVersion: String,
    val targetFirmwareVersion: String,
    val filename: String,
    val sha256: String,
    val sizeBytes: Long,
    val downloadUrl: String? = null,
)

internal sealed interface CyanBridgeLineLookup {
    data class Available(val offer: CyanBridgeLineOffer) : CyanBridgeLineLookup
    data object NotAvailable : CyanBridgeLineLookup

    /** HTTP 429: stay quiet and ask again on the next connection. */
    data object RateLimited : CyanBridgeLineLookup
    data class Failed(val reason: String) : CyanBridgeLineLookup

    /** For logs: never includes the signed download URL. */
    fun summary(): String = when (this) {
        is Available -> "available ${offer.targetFirmwareVersion} (${offer.sizeBytes} bytes)"
        NotAvailable -> "not available"
        RateLimited -> "rate limited"
        is Failed -> "failed: $reason"
    }
}

internal const val MAX_CYANBRIDGE_LINE_IMAGE_BYTES = 8L * 1024L * 1024L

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
): CyanBridgeLineLookup {
    if (statusCode == 429) return CyanBridgeLineLookup.RateLimited
    if (statusCode != 200) return CyanBridgeLineLookup.Failed("HTTP $statusCode")
    val json = runCatching { JSONObject(body) }.getOrNull()
        ?: return CyanBridgeLineLookup.Failed("not JSON")
    if (!json.optBoolean("available", false)) return CyanBridgeLineLookup.NotAvailable

    val offer = CyanBridgeLineOffer(
        hardwareVersion = json.optString("ble_hardware_version").trim(),
        baseFirmwareVersion = json.optString("base_ble_firmware_version").trim(),
        targetFirmwareVersion = json.optString("target_ble_firmware_version").trim(),
        filename = json.optString("filename").trim(),
        sha256 = json.optString("sha256").trim().lowercase(),
        sizeBytes = json.optLong("size_bytes", -1L),
        downloadUrl = json.optString("download_url").trim().takeIf { it.isNotEmpty() && it != "null" },
    )
    val problem = when {
        !isExactFirmwareBaseMatch(offer.hardwareVersion, installed.hardwareVersion) -> "different hardware"
        !isExactFirmwareBaseMatch(offer.baseFirmwareVersion, installed.firmwareVersion) -> "different installed build"
        offer.targetFirmwareVersion.isBlank() -> "no target build"
        offer.targetFirmwareVersion.equals(offer.baseFirmwareVersion, ignoreCase = true) -> "already installed"
        !isSafeFirmwareFilename(offer.filename) -> "unsafe file name"
        !offer.filename.endsWith(".bin", ignoreCase = true) -> "not a .bin file"
        !isSha256Hex(offer.sha256) -> "bad sha256"
        offer.sizeBytes !in 1L..MAX_CYANBRIDGE_LINE_IMAGE_BYTES -> "bad size"
        requireDownloadUrl && !isAllowedDownloadUrl(offer.downloadUrl, debugBuild) -> "bad download URL"
        else -> null
    }
    return if (problem == null) CyanBridgeLineLookup.Available(offer) else CyanBridgeLineLookup.Failed(problem)
}

private fun isAllowedDownloadUrl(url: String?, debugBuild: Boolean): Boolean {
    if (url == null) return false
    val parsed = runCatching { URL(url) }.getOrNull() ?: return false
    if (parsed.host.isNullOrBlank()) return false
    return parsed.protocol.equals("https", ignoreCase = true) || allowsDebugLocalHttp(url, debugBuild)
}

/** True when [file] is exactly the image the server described (size first, then SHA-256). */
internal fun isExpectedFirmwareImage(file: File, sha256: String, sizeBytes: Long): Boolean =
    file.isFile && file.length() == sizeBytes && isSha256Hex(sha256) &&
        firmwareSha256Hex(file).equals(sha256, ignoreCase = true)

/** When the update may be offered: connection, authorization and the per-unit "Not now" choice. */
internal object CyanBridgeLinePolicy {
    const val SNOOZE_MS = 3L * 24L * 60L * 60L * 1000L

    /**
     * Connect-time HeyCyan authorization outcomes after which an install may run. Anything else
     * (bound to another account, a missed button press, no reply) waits for a later connection.
     */
    private val READY_RESULTS = setOf(
        OfflineUnlockResult.SUCCESS,
        OfflineUnlockResult.ALREADY_UNLOCKED,
        OfflineUnlockResult.NOT_REQUIRED,
    )

    fun authorizationAllowsOffer(result: OfflineUnlockResult): Boolean = result in READY_RESULTS

    /** A snooze further away than [SNOOZE_MS] (clock moved back) counts as expired. */
    fun isSnoozed(snoozedUntilMs: Long, nowMs: Long): Boolean =
        snoozedUntilMs > nowMs && snoozedUntilMs - nowMs <= SNOOZE_MS

    fun snoozeUntil(nowMs: Long): Long = nowMs + SNOOZE_MS

    /** Preference key part for one unit and installed build. */
    fun snoozeKey(mac: String, firmwareVersion: String): String =
        (mac.uppercase().replace(':', '_') + "_" + firmwareVersion.trim())
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
}

/** Hands out at most one offer per glasses connection. */
internal class OncePerConnection {
    private var generation = 0L
    private var claimedGeneration = -1L

    /** A token for this connection the first time, null afterwards until [reset]. */
    @Synchronized
    fun claim(): Long? {
        if (claimedGeneration == generation) return null
        claimedGeneration = generation
        return generation
    }

    @Synchronized
    fun isCurrent(token: Long): Boolean = token == generation

    /** The glasses disconnected: the next connection may be offered again. */
    @Synchronized
    fun reset() {
        generation++
    }
}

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
