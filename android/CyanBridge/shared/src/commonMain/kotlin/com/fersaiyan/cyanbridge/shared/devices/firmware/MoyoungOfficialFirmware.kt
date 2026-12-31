package com.fersaiyan.cyanbridge.shared.devices.firmware

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** A newer firmware MoYoung's update server offers for one chip of these glasses. */
data class MoyoungOtaOffer(
    val version: String,
    val url: String,
    val md5: String,
    val size: Long,
    /** For the camera (AllWinner) chip; otherwise for the main (JieLi) chip. */
    val cameraChip: Boolean,
)

/**
 * MoYoung's update server, as its SDK 0.0.7 and its Da Echo app use it (docs/OTA_FIRMWARE_SOURCES.md): one POST with both
 * chips' versions and the glasses' Bluetooth address, answered with the firmware for one chip. Never ask on the app's own
 * initiative: the address identifies the glasses.
 */
object MoyoungOfficialFirmware {
    const val CHECK_URL = "https://altair.moyoung.com/api/v1/firmware/check-upgrade"

    /** What MoYoung's app sends for a camera version it does not know. */
    private const val UNKNOWN_CAMERA = "MOY"
    private const val CAMERA_CHIP = 2
    private const val MAIN_CHIP = 1
    private val VERSION = Regex("(?:(.+)-)?(\\d+(?:\\.\\d+)+)")
    private val MD5 = Regex("[0-9a-f]{32}")
    private val json = Json { ignoreUnknownKeys = true }

    fun requestBody(address: String, firmware: String, camera: String?): String = buildJsonObject {
        put("mac", address)
        put("fw1_ver", firmware)
        put("fw2_ver", camera ?: UNKNOWN_CAMERA)
    }.toString()

    /** `MOY-A253` of `MOY-A253-0.0.8`; null when the version names no model. */
    fun modelOf(version: String?): String? = version?.trim()?.let(VERSION::matchEntire)?.groupValues?.get(1)?.takeIf { it.isNotEmpty() }

    /** `0.0.8` of `MOY-A253-0.0.8`; null when there is no number. */
    fun numberOf(version: String?): String? = version?.trim()?.let(VERSION::matchEntire)?.groupValues?.get(2)

    /** Why [offered] must not go onto a chip that runs [installed]; null when it is a newer version for the same model. */
    fun refusal(offered: String, installed: String?): String? {
        val current = numberOf(installed) ?: return "The glasses did not report the version of this chip."
        val next = numberOf(offered) ?: return "The offered firmware names no version."
        val model = modelOf(installed)
        val forModel = modelOf(offered)
        return when {
            model != null && !model.equals(forModel, ignoreCase = true) ->
                "This firmware is for ${forModel ?: "an unknown model"}, but these glasses are $model."
            FamilyFirmwareRules.compareVersions(next, current) <= 0 -> "The glasses already run firmware $installed."
            else -> null
        }
    }

    /**
     * The offer in the server's answer, or null when there is nothing newer. Throws [IllegalArgumentException] for an
     * answer that is not understood or cannot be verified after the download.
     */
    fun parseOffer(body: String, firmware: String, camera: String?): MoyoungOtaOffer? {
        val root = runCatching { json.parseToJsonElement(body) as JsonObject }.getOrNull()
            ?: throw IllegalArgumentException("The MoYoung update server sent an unexpected answer.")
        fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        require(root.text("status").equals("ok", ignoreCase = true)) { "The MoYoung update server refused the check." }
        val data = root["data"] as? JsonObject ?: return null
        if (data.text("has_upgrade") != "true") return null
        val cameraChip = when (val chip = (data["firmware_num"] as? JsonPrimitive)?.intOrNull) {
            MAIN_CHIP -> false
            CAMERA_CHIP -> true
            else -> throw IllegalArgumentException("The MoYoung update server offers firmware for a chip CyanBridge does not know ($chip).")
        }
        val offer = MoyoungOtaOffer(
            version = data.text("firmware_ver"),
            url = data.text("firmware_file"),
            md5 = data.text("firmware_md5").lowercase(),
            size = (data["firmware_size"] as? JsonPrimitive)?.longOrNull ?: 0L,
            cameraChip = cameraChip,
        )
        require(isAllowedDownload(offer.url)) { "The MoYoung update server named an unexpected download." }
        require(MD5.matches(offer.md5) && offer.size > 0) { "The MoYoung update server gave no size or checksum to verify the file." }
        refusal(offer.version, if (cameraChip) camera else firmware)?.let { throw IllegalArgumentException(it) }
        return offer
    }

    fun isAllowedDownload(url: String): Boolean = Regex("https://[A-Za-z0-9.-]+/\\S+").matches(url)

    fun expectation(offer: MoyoungOtaOffer) = DownloadExpectation(size = offer.size, md5 = offer.md5, sha256 = null)
}
