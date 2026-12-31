package com.fersaiyan.cyanbridge.shared.ota

import com.fersaiyan.cyanbridge.ota.FirmwareIdentity
import com.fersaiyan.cyanbridge.ota.CyanBridgeLineLookup
import com.fersaiyan.cyanbridge.ota.CyanBridgeLineOffer
import com.fersaiyan.cyanbridge.ota.CyanBridgeLineChip
import com.fersaiyan.cyanbridge.ota.parseCyanBridgeLineReply
import com.fersaiyan.cyanbridge.shared.customization.GlassesCustomizationViewModel.Companion.encodeQuery
import com.fersaiyan.cyanbridge.shared.devices.firmware.EyevueOfficialFirmware
import com.fersaiyan.cyanbridge.shared.devices.firmware.EyevueOtaOffer
import com.fersaiyan.cyanbridge.shared.devices.firmware.MoyoungOfficialFirmware
import com.fersaiyan.cyanbridge.shared.devices.firmware.MoyoungOtaOffer
import kotlinx.coroutines.CancellationException

class FirmwareHttpReply(val status: Int, val headers: Map<String, String>, val body: ByteArray) {
    fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
}

/** GET for update checks and images. Never follows a redirect, and fails once a reply exceeds [get]'s limit. */
fun interface FirmwareHttp {
    suspend fun get(url: String, headers: Map<String, String>, maxBytes: Long, onProgress: (Int?) -> Unit): FirmwareHttpReply
}

/** POST of a JSON [body][post], for update servers that want one. */
fun interface FirmwareJsonPost {
    suspend fun post(url: String, body: String, maxBytes: Long): FirmwareHttpReply
}

/** Lowercase hex digests, from the platform. */
interface FirmwareDigests {
    fun md5(bytes: ByteArray): ByteArray
    fun sha256(bytes: ByteArray): ByteArray
}

internal fun ByteArray.toHexText(): String = joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

private const val MAX_REPLY_BYTES = 256L * 1024

/** EyeVue's update server, with the rules of Android's EyevueOfficialClient. */
class EyevueUpdateServer(private val http: FirmwareHttp, private val digests: FirmwareDigests) {
    /** The newer Bluetooth firmware offered for [modelCode] at [version], or null when up to date. */
    suspend fun check(modelCode: String, version: String): EyevueOtaOffer? {
        var lastError: String? = null
        for (host in EyevueOfficialFirmware.HOSTS) {
            val url = EyevueOfficialFirmware.checkUrl(host, modelCode, version)
                ?: throw FirmwareUpdateException("The glasses reported an unexpected model or version ($modelCode $version).")
            val reply = try {
                http.get(url, mapOf("Accept" to "application/json"), MAX_REPLY_BYTES) {}
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                lastError = error.message
                continue
            }
            if (reply.status != 200) {
                lastError = "HTTP ${reply.status} from ${host.removePrefix("https://").substringBefore('/')}"
                continue
            }
            return EyevueOfficialFirmware.parseOffer(reply.body.decodeToString(), modelCode, version)
        }
        throw FirmwareUpdateException("Could not reach the EyeVue update server (${lastError ?: "no answer"}).")
    }

    /** Downloads the offer's image and verifies size, MD5 and (for known versions) sha256. */
    suspend fun download(offer: EyevueOtaOffer, onProgress: (Int?) -> Unit): ByteArray {
        if (!EyevueOfficialFirmware.isAllowedDownload(offer.bleUrl)) throw FirmwareUpdateException("Unexpected firmware download address.")
        val reply = http.get(offer.bleUrl, emptyMap(), MAX_IMAGE_BYTES, onProgress)
        if (reply.status != 200) throw FirmwareUpdateException("The firmware download failed (HTTP ${reply.status}).")
        val expected = EyevueOfficialFirmware.expectation(
            offer,
            contentLength = reply.header("Content-Length")?.trim()?.toLongOrNull(),
            contentMd5Base64 = reply.header("Content-MD5"),
            etag = reply.header("ETag"),
        )
        EyevueOfficialFirmware.verifyDownload(
            expected, reply.body.size.toLong(), digests.md5(reply.body).toHexText(), digests.sha256(reply.body).toHexText(),
        )?.let { throw FirmwareUpdateException(it) }
        return reply.body
    }

    private companion object {
        const val MAX_IMAGE_BYTES = 8L * 1024 * 1024
    }
}

/** MoYoung's update server, with the rules of [MoyoungOfficialFirmware] (Android: MoyoungFirmwareInstaller). */
class MoyoungUpdateServer(private val http: FirmwareHttp, private val post: FirmwareJsonPost, private val digests: FirmwareDigests) {
    /** The newer firmware for one chip of the glasses with Bluetooth address [address], or null when up to date. */
    suspend fun check(address: String, firmware: String, camera: String?): MoyoungOtaOffer? {
        val reply = try {
            post.post(MoyoungOfficialFirmware.CHECK_URL, MoyoungOfficialFirmware.requestBody(address, firmware, camera), MAX_REPLY_BYTES)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            throw FirmwareUpdateException("Could not reach the MoYoung update server (${error.message ?: "no answer"}).")
        }
        if (reply.status != 200) throw FirmwareUpdateException("Could not reach the MoYoung update server (HTTP ${reply.status}).")
        return try {
            MoyoungOfficialFirmware.parseOffer(reply.body.decodeToString(), firmware, camera)
        } catch (error: IllegalArgumentException) {
            throw FirmwareUpdateException(error.message ?: "The MoYoung update server sent an unexpected answer.")
        }
    }

    /** Downloads the offer's image and verifies its size and MD5. */
    suspend fun download(offer: MoyoungOtaOffer, onProgress: (Int?) -> Unit): ByteArray {
        if (!MoyoungOfficialFirmware.isAllowedDownload(offer.url)) throw FirmwareUpdateException("Unexpected firmware download address.")
        if (offer.size > MAX_IMAGE_BYTES) throw FirmwareUpdateException("The firmware is unexpectedly large.")
        val reply = http.get(offer.url, emptyMap(), offer.size, onProgress)
        if (reply.status != 200) throw FirmwareUpdateException("The firmware download failed (HTTP ${reply.status}).")
        EyevueOfficialFirmware.verifyDownload(
            MoyoungOfficialFirmware.expectation(offer), reply.body.size.toLong(),
            digests.md5(reply.body).toHexText(), digests.sha256(reply.body).toHexText(),
        )?.let { throw FirmwareUpdateException(it) }
        return reply.body
    }

    private companion object {
        const val MAX_IMAGE_BYTES = 64L * 1024 * 1024
    }
}

/** CyanBridge's own HeyCyan Bluetooth firmware (Android: CyanBridgeLineClient). Works without an account. */
class CyanBridgeLineServer(
    private val http: FirmwareHttp,
    private val digests: FirmwareDigests,
    private val relayBaseUrl: () -> String,
    private val apiToken: () -> String,
) {
    /** The offer for [installed], or null when there is none. */
    suspend fun check(installed: FirmwareIdentity): CyanBridgeLineOffer? = request(installed, download = false)

    /** The image for [installed]; it must still be the build [expected] named. */
    suspend fun download(installed: FirmwareIdentity, expected: CyanBridgeLineOffer, onProgress: (Int?) -> Unit): ByteArray {
        val offer = request(installed, download = true)
        val url = offer?.downloadUrl
        if (offer == null || url == null || offer.copy(downloadUrl = null) != expected.copy(downloadUrl = null)) {
            throw FirmwareUpdateException("The offered firmware changed. Check for updates again.")
        }
        val reply = http.get(url, emptyMap(), offer.sizeBytes, onProgress)
        if (reply.status != 200) throw FirmwareUpdateException("The firmware download failed (HTTP ${reply.status}).")
        if (reply.body.size.toLong() != offer.sizeBytes) {
            throw FirmwareUpdateException("The download is incomplete (${reply.body.size} of ${offer.sizeBytes} bytes).")
        }
        if (!digests.sha256(reply.body).toHexText().equals(offer.sha256, ignoreCase = true)) {
            throw FirmwareUpdateException("The download does not match the published firmware (sha256 mismatch).")
        }
        return reply.body
    }

    private suspend fun request(installed: FirmwareIdentity, download: Boolean): CyanBridgeLineOffer? {
        if (!installed.isComplete()) throw FirmwareUpdateException("The glasses did not report their firmware version.")
        val base = relayBaseUrl().trim().trimEnd('/')
        if (!isHttps(base)) throw FirmwareUpdateException("Firmware relay must use HTTPS")
        val url = "$base/api/firmware/cyanbridge-line?bleHardwareVersion=${encodeQuery(installed.hardwareVersion)}" +
            "&bleFirmwareVersion=${encodeQuery(installed.firmwareVersion)}" + if (download) "&download=1" else ""
        val headers = buildMap {
            put("Accept", "application/json")
            apiToken().takeIf { it.isNotBlank() }?.let { put("Authorization", "Bearer $it") }
        }
        val reply = http.get(url, headers, MAX_REPLY_BYTES) {}
        return when (val lookup = parseCyanBridgeLineReply(reply.status, reply.body.decodeToString(), installed, download, isAllowedDownloadUrl = ::isHttps)) {
            is CyanBridgeLineLookup.Available -> lookup.offer
            CyanBridgeLineLookup.NotAvailable -> null
            CyanBridgeLineLookup.RateLimited -> throw FirmwareUpdateException("Too many requests. Please wait a moment and try again.")
            is CyanBridgeLineLookup.Failed -> throw FirmwareUpdateException("The update check failed (${lookup.reason}).")
        }
    }

    companion object {
        val MAX_IMAGE_BYTES = CyanBridgeLineChip.BLUETOOTH.maxImageBytes

        internal fun isHttps(url: String): Boolean =
            url.startsWith("https://", ignoreCase = true) && url.drop(8).substringBefore('/').isNotBlank()
    }
}
