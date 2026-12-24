package com.fersaiyan.cyanbridge.shared.glasses

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Hotspot media import of HeyCyan-protocol glasses. Every HeyCyan firmware since Aug 2025 has it
 * (the vendor apps call it "AP import" / "compatibility transfer"); AQC glasses (firmware `AQC…`,
 * e.g. M08T `AQC14M08_…` and AIMB-G2 Pro `AQC01G2PRO_…`) need it. Their companion app (Prism Pro)
 * imports media over the glasses' own hotspot:
 *
 * 1. BLE glassesControl `02 01 04 02` (transfer mode, hotspot). `02 01 04 01` asks for Wi-Fi
 *    Direct instead. The 4th byte is required: the 3-byte HeyCyan form is never acknowledged.
 * 2. The phone joins the hotspot [hotspotSsid] with [HOTSPOT_PASSWORD].
 * 3. The glasses report their IP over BLE (device notify type 8); on a hotspot they are also the
 *    gateway.
 * 4. `GET http://<ip>:80/storage/sd0/C/DCIM/1/vf_list.txt` returns JSON
 *    `{"file_list":[{"f":"<path>", ...}]}`; each file is at `http://<ip>:80/<path>`.
 * 5. `02 01 09` leaves transfer mode, as for HeyCyan.
 */
object AqcHotspotProtocol {
    val TRANSFER_MODE_HOTSPOT: ByteArray = byteArrayOf(0x02, 0x01, 0x04, 0x02)

    /**
     * C11M10A starts its hotspot on 5 GHz (channel 36); the 5th byte `02` asks for 2.4 GHz (channel 9). Send it only to
     * C11M10A: other models store the hotspot mode only from the exact 4-byte command.
     */
    val TRANSFER_MODE_HOTSPOT_24GHZ: ByteArray = byteArrayOf(0x02, 0x01, 0x04, 0x02, 0x02)
    val TRANSFER_MODE_WIFI_DIRECT: ByteArray = byteArrayOf(0x02, 0x01, 0x04, 0x01)
    /** The Wi-Fi chip's update over Wi-Fi Direct and over the glasses' hotspot; the bytes mean the same as for transfers. */
    val UPDATE_MODE_WIFI_DIRECT: ByteArray = byteArrayOf(0x02, 0x01, 0x05, 0x01)
    val UPDATE_MODE_HOTSPOT: ByteArray = byteArrayOf(0x02, 0x01, 0x05, 0x02)
    val UPDATE_MODE_HOTSPOT_24GHZ: ByteArray = byteArrayOf(0x02, 0x01, 0x05, 0x02, 0x02)
    val EXIT_TRANSFER_MODE: ByteArray = byteArrayOf(0x02, 0x01, 0x09)

    /** Fixed in the vendor app for every unit. */
    const val HOTSPOT_PASSWORD = "123456789"

    const val FILE_LIST_PATH = "/storage/sd0/C/DCIM/1/vf_list.txt"

    private const val MAX_NAME_LENGTH = 20

    /** The hotspot the glasses announce once it is up. */
    data class HotspotCredentials(val ssid: String, val password: String)

    /**
     * The glasses' delayed transfer reply (command 0x41 payload)
     * `02 01 04 <state> <ssidLen u16 LE> <pskLen u16 LE> <ssid> <psk>`; null for any other payload.
     */
    fun parseHotspotAnnouncement(payload: ByteArray): HotspotCredentials? {
        if (payload.size < 8) return null
        if (payload[0].toInt() != 0x02 || payload[1].toInt() != 0x01 || payload[2].toInt() != 0x04) return null
        val ssidLength = (payload[4].toInt() and 0xFF) or ((payload[5].toInt() and 0xFF) shl 8)
        val pskLength = (payload[6].toInt() and 0xFF) or ((payload[7].toInt() and 0xFF) shl 8)
        if (ssidLength !in 1..32 || pskLength !in 8..63 || payload.size < 8 + ssidLength + pskLength) return null
        val ssid = payload.copyOfRange(8, 8 + ssidLength).decodeToString().trimEnd('\u0000')
        val psk = payload.copyOfRange(8 + ssidLength, 8 + ssidLength + pskLength).decodeToString().trimEnd('\u0000')
        if (ssid.isBlank() || psk.length < 8 || (ssid + psk).any { it.code < 0x20 || it == '\uFFFD' }) return null
        return HotspotCredentials(ssid, psk)
    }

    fun isAqcFirmware(firmwareVersion: String?): Boolean =
        firmwareVersion?.trim()?.startsWith("AQC", ignoreCase = true) == true

    /**
     * The hotspot SSID the vendor app joins: the BLE name without its `_XXXX` suffix when that
     * suffix is the last 4 hex digits of the MAC, cut to 20 characters, then `_` and the BLE MAC
     * without colons. Example: `M08T_A95F` at `AA:BB:CC:DD:A9:5F` -> `M08T_AABBCCDDA95F`.
     */
    fun hotspotSsid(bleName: String, bleMac: String): String {
        // Fallback only: the glasses announce the real name (see [parseHotspotAnnouncement]).
        val mac = bleMac.replace(":", "").uppercase()
        var name = bleName.trim()
        if (name.contains('_')) {
            val parts = name.split("_", limit = 6)
            if (parts.last().equals(mac.takeLast(4), ignoreCase = true)) {
                name = if (parts.size > 2) parts.dropLast(1).joinToString("_") else parts[0]
            }
        }
        return name.take(MAX_NAME_LENGTH) + "_" + mac
    }

    fun fileListUrl(ip: String): String = "http://$ip:80$FILE_LIST_PATH"

    fun fileUrl(ip: String, path: String): String = "http://$ip:80/" + path.trimStart('/')

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** The file paths in a `vf_list.txt` body; empty for an empty list, null when unreadable. */
    fun parseFileList(body: String): List<String>? {
        val root = runCatching { json.parseToJsonElement(body.trim()) }.getOrNull() as? JsonObject ?: return null
        val list = root["file_list"] as? JsonArray ?: return null
        return list.mapNotNull { entry ->
            (entry as? JsonObject)?.get("f")?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        }
    }
}
