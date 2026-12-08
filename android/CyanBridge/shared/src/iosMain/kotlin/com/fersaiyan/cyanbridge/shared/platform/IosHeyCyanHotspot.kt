package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.devices.UnitMac
import com.fersaiyan.cyanbridge.shared.glasses.AqcHotspotProtocol
import com.fersaiyan.cyanbridge.shared.network.GlassesWifiNotify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A whole HeyCyan serial frame `[0xBC, opcode, len LE16, crc LE16, payload]` (Android: HeyCyanAuthProtocol.parseBcFrame
 * on the raw reply channel). [bytes] is the frame itself, for the parsers that index it from the header
 * ([GlassesWifiNotify] reads the notify type at byte 6).
 */
internal class HeyCyanSerialFrame private constructor(val opcode: Int, val payload: ByteArray, val bytes: ByteArray) {
    companion object {
        const val HEADER = 6
        const val OPCODE_GLASSES_CONTROL = 0x41
        const val OPCODE_DEVICE_NOTIFY = 0x73

        /** Null for anything that is not a complete 0xBC frame. */
        fun parse(bytes: ByteArray): HeyCyanSerialFrame? {
            if (bytes.size < HEADER || bytes[0] != 0xBC.toByte()) return null
            val length = (bytes[2].toInt() and 0xFF) or ((bytes[3].toInt() and 0xFF) shl 8)
            if (bytes.size < HEADER + length) return null
            return HeyCyanSerialFrame(bytes[1].toInt() and 0xFF, bytes.copyOfRange(HEADER, HEADER + length), bytes)
        }
    }

    /** The glasses' delayed transfer reply naming their hotspot (0x41 `02 01 04 <state> …`), else null. */
    fun hotspotAnnouncement(): AqcHotspotProtocol.HotspotCredentials? =
        if (opcode == OPCODE_GLASSES_CONTROL) AqcHotspotProtocol.parseHotspotAnnouncement(payload) else null

    /** The Wi-Fi IP of a device notify of type 8 (Android DeviceNotify `loadData[6] == 0x08`), else null. */
    fun notifiedGlassesIp(): String? =
        if (opcode == OPCODE_DEVICE_NOTIFY) (GlassesWifiNotify.parse(bytes) as? GlassesWifiNotify.GlassesIp)?.ip else null
}

/**
 * The last hotspot name and password the glasses announced (Android: HeyCyanHotspotAnnouncement). QCSDK's
 * openWifi reply covers HeyCyan's own transfer mode; after the 4-byte hotspot command the name only comes in this
 * delayed 0x41 frame.
 */
internal class HotspotAnnouncements(private val clock: () -> Long = ::platformElapsedRealtimeMillis) {
    private class Entry(val credentials: AqcHotspotProtocol.HotspotCredentials, val atMs: Long)

    private val last = MutableStateFlow<Entry?>(null)

    fun onAnnouncement(credentials: AqcHotspotProtocol.HotspotCredentials) {
        last.value = Entry(credentials, clock())
    }

    /** The announcement received at or after [sinceMs], if any. */
    fun since(sinceMs: Long): AqcHotspotProtocol.HotspotCredentials? =
        last.value?.takeIf { it.atMs >= sinceMs }?.credentials

    /** Waits up to [timeoutMs] for an announcement received at or after [sinceMs]. */
    suspend fun await(sinceMs: Long, timeoutMs: Long): AqcHotspotProtocol.HotspotCredentials? =
        withTimeoutOrNull(timeoutMs) { last.first { it != null && it.atMs >= sinceMs } }?.credentials
}

/** Pure steps of the hotspot transfer that do not touch the radio (Android: HeyCyanHotspotSync). */
internal object HeyCyanHotspotPlan {
    /** Common hotspot gateways the vendor demo probes too. */
    private val DEFAULT_GLASSES_IPS = listOf("192.168.31.1", "192.168.43.1", "192.168.4.1")
    private val NAME_SUFFIX = Regex("_([0-9A-Fa-f]{4})$")

    /** C11M10A starts its hotspot on 5 GHz; a failed join asks once for 2.4 GHz (Android isFiveGhzHotspotFirmware). */
    fun isFiveGhzHotspotFirmware(vararg firmwareVersions: String?): Boolean =
        firmwareVersions.any { it?.trim()?.startsWith("C11M10A", ignoreCase = true) == true }

    /**
     * The hotspot name the vendor apps derive ([AqcHotspotProtocol.hotspotSsid]), when it can be trusted on iOS. The
     * rule needs the BLE address, which iOS never exposes; QCSDK only reports the classic one, which can differ
     * ([UnitMac]). It is used only when the BLE name ends in `_XXXX` equal to the classic address's last four hex
     * digits: the vendor builds that suffix from the BLE address, so then both addresses are the same. Null otherwise.
     */
    fun derivedSsid(bleName: String?, classicMac: String?): String? {
        val name = bleName?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val mac = UnitMac.normalize(classicMac) ?: return null
        val suffix = NAME_SUFFIX.find(name)?.groupValues?.get(1) ?: return null
        if (!suffix.equals(mac.replace(":", "").takeLast(4), ignoreCase = true)) return null
        return AqcHotspotProtocol.hotspotSsid(name, mac)
    }

    /**
     * Addresses to probe for the glasses' HTTP server once the phone is on their hotspot, most trusted first: the
     * address QCSDK reports (also rotated by one octet, as QCSDK reports it as e.g. 3.192.168.31), the one the glasses
     * sent in a type-8 device notify, the common hotspot gateways, then the gateway guessed from the phone's own
     * Wi-Fi address (on their hotspot the glasses are the gateway; Android reads the route's gateway).
     */
    fun ipCandidates(qcsdkIp: String?, notifiedIp: String?, guessedGateway: String?): List<String> {
        val candidates = mutableListOf<String>()
        val reported = qcsdkIp?.trim()?.takeIf { it.isNotEmpty() }
        reported?.split('.')?.mapNotNull { it.toIntOrNull() }?.takeIf { it.size == 4 }?.let { octets ->
            if (octets[0] in PRIVATE_FIRST_OCTETS) candidates += reported
            if (octets[1] in PRIVATE_FIRST_OCTETS) candidates += (octets.drop(1) + octets[0]).joinToString(".")
        }
        notifiedIp?.trim()?.takeIf(::isIpv4)?.let { candidates += it }
        candidates += DEFAULT_GLASSES_IPS
        // As reported, after the known-good forms (the old candidate order): sequential probes try it last.
        reported?.let { candidates += it }
        guessedGateway?.takeIf(::isIpv4)?.let { candidates += it }
        return candidates.distinct()
    }

    /**
     * The first host of the phone's Wi-Fi subnet ([address] masked by [netmask], /24 when unknown), which is where
     * the glasses sit on their own hotspot. Null for an unusable address or when the phone itself holds it.
     */
    fun gatewayGuess(address: String?, netmask: String?): String? {
        val ip = address?.let(::ipv4Octets) ?: return null
        if (ip[0] == 169 && ip[1] == 254) return null // link-local: no DHCP answer yet
        val mask = netmask?.let(::ipv4Octets) ?: intArrayOf(255, 255, 255, 0)
        val network = IntArray(4) { ip[it] and mask[it] }
        val hostBits = IntArray(4) { mask[it].inv() and 0xFF }
        if (hostBits.all { it == 0 }) return null
        network[3] = network[3] or 1
        if (network.contentEquals(ip)) return null
        return network.joinToString(".")
    }

    private val PRIVATE_FIRST_OCTETS = setOf(10, 172, 192)

    private fun isIpv4(value: String): Boolean = ipv4Octets(value) != null

    private fun ipv4Octets(value: String): IntArray? {
        val parts = value.trim().split('.')
        if (parts.size != 4) return null
        val octets = parts.map { it.toIntOrNull() ?: return null }
        if (octets.any { it !in 0..255 }) return null
        return octets.toIntArray()
    }
}
