package com.fersaiyan.cyanbridge.shared.devices

import com.fersaiyan.cyanbridge.shared.glasses.AqcHotspotProtocol

/**
 * The HeyCyan/AQC device-info request (vendor SDK `syncDeviceInfo`, opcode 0x43) written on de5bf72a, and its reply
 * on de5bf729. The glasses answer it before authentication and binding, so it also works on locked units or units
 * bound to another phone.
 *
 * Reply: `BC 43 len16 crc16 | 00 | fwLen16 hwLen16 wifiFwLen16 wifiHwLen16 (LE) | the four strings`.
 */
object HeyCyanDeviceInfoFrame {
    const val OPCODE = 0x43
    const val WRITE_UUID = "de5bf72a-d711-4e47-af26-65e3012a5dc7"
    const val NOTIFY_UUID = "de5bf729-d711-4e47-af26-65e3012a5dc7"

    /** `bc 43 02 00 01 b0 00 00`: payload `00 00`, CRC-16/MODBUS 0xb001. One write; fits a 23-byte MTU. */
    val REQUEST: ByteArray = byteArrayOf(0xBC.toByte(), 0x43, 0x02, 0x00, 0x01, 0xB0.toByte(), 0x00, 0x00)

    data class Info(val firmware: String, val hardware: String, val wifiFirmware: String, val wifiHardware: String)

    /**
     * Parses the reply from the concatenated notify stream (the firmware splits it into 20-byte notifies). Null while
     * incomplete or when [stream] does not start with a 0x43 reply.
     */
    fun parse(stream: ByteArray): Info? {
        if (stream.size < 6 || stream[0] != 0xBC.toByte() || stream[1] != OPCODE.toByte()) return null
        val len = u16(stream, 2)
        if (stream.size < 6 + len || len < 9) return null
        val p = stream.copyOfRange(6, 6 + len)
        val lengths = IntArray(4) { u16(p, 1 + 2 * it) }
        if (9 + lengths.sum() > p.size) return null
        var offset = 9
        val texts = lengths.map { n -> p.copyOfRange(offset, offset + n).decodeToString().trim('\u0000', ' ').also { offset += n } }
        return Info(texts[0], texts[1], texts[2], texts[3])
    }

    private fun u16(b: ByteArray, at: Int) = (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)
}

/** What one pairing-time check saw. Null fields: not reached / not available. */
data class ProtocolEvidence(
    /** GATT services after discovery; null when the check did not get that far. */
    val gattServices: List<String>?,
    /** Device Information Service firmware revision (0x2a26) and hardware revision (0x2a27). */
    val disFirmware: String? = null,
    val disHardware: String? = null,
    /** The HeyCyan/AQC 0x43 reply, when the glasses have the HeyCyan service. */
    val deviceInfo: HeyCyanDeviceInfoFrame.Info? = null,
)

/** The protocol the glasses speak. [aqc]: HeyCyan protocol with AQC (hotspot) media sync. */
data class ProtocolDetection(
    val family: DeviceClass?,
    val aqc: Boolean,
    /** Where the family came from: "gatt", "dis", "device_info", or "none". */
    val source: String,
    val firmware: String?,
    /** MoYoung glasses of the kind CyanBridge cannot speak to ([BleDeviceClassifier.hasOnlyMoyoungJsonService]). */
    val isMoyoungJson: Boolean = false,
)

enum class PairingAction {
    /** The choice matches the glasses. */
    CONNECT,

    /** HeyCyan chosen, AQC firmware found: same protocol, AQC (hotspot) mode turned on without asking. */
    CONNECT_WITH_AQC_SWITCHED,

    /** Another family's protocol: ask, defaulting to the detected family. */
    ASK_SWITCH_FAMILY,

    /** Services of no family CyanBridge supports. */
    ASK_UNKNOWN,

    /** MoYoung glasses whose protocol CyanBridge does not speak: say so instead of "not recognised". */
    ASK_MOYOUNG_UNSUPPORTED,

    /** The check could not read the glasses: connect as chosen and let the connection verify it (firmware hook). */
    CONNECT_UNVERIFIED,
}

data class PairingDecision(val action: PairingAction, val family: DeviceClass, val aqc: Boolean)

/**
 * Pairing-time protocol detection. Order (cheapest and most certain first):
 * 1. GATT service set -> family (HeyCyan protocol / EyeVue / TuneBuds / MYVU / MemoMind / MoYoung), as before.
 * 2. HeyCyan protocol only: the firmware strings tell HeyCyan from AQC, because both share one firmware SDK and the
 *    same GATT database. Device Information first (standard read, no vendor state), then the 0x43 device-info reply.
 * Field reports (2026-11-30): AQC units passed the old service-only check as HeyCyan (3 of 3), so their media sync
 * ran the wrong flow; a GATT list alone cannot fix that.
 */
object GlassesProtocolDetector {

    fun detect(evidence: ProtocolEvidence): ProtocolDetection? {
        val services = evidence.gattServices ?: return null
        val family = BleDeviceClassifier.classifyByGattServices(services)
            ?: return ProtocolDetection(
                family = null,
                aqc = false,
                source = "none",
                firmware = evidence.disFirmware,
                isMoyoungJson = BleDeviceClassifier.hasOnlyMoyoungJsonService(services),
            )
        if (family != DeviceClass.HEY_CYAN) return ProtocolDetection(family, aqc = false, source = "gatt", firmware = evidence.disFirmware)
        val dis = evidence.disFirmware?.trim()?.takeIf { it.isNotEmpty() }
        val info = evidence.deviceInfo?.firmware?.trim()?.takeIf { it.isNotEmpty() }
        val firmware = dis ?: info
        val source = when {
            dis != null -> "dis"
            info != null -> "device_info"
            else -> "gatt"
        }
        return ProtocolDetection(DeviceClass.HEY_CYAN, AqcHotspotProtocol.isAqcFirmware(firmware), source, firmware)
    }

    /**
     * [chosen]/[chosenAqc]: the user's pick. A failed check (null) connects as chosen; the connection's own firmware
     * read still turns the AQC mode on (DeviceProfileStore.onHeyCyanFirmwareVersion).
     */
    fun decide(chosen: DeviceClass, chosenAqc: Boolean, detection: ProtocolDetection?): PairingDecision {
        if (detection == null) return PairingDecision(PairingAction.CONNECT_UNVERIFIED, chosen, chosenAqc)
        val family = detection.family ?: return PairingDecision(
            if (detection.isMoyoungJson) PairingAction.ASK_MOYOUNG_UNSUPPORTED else PairingAction.ASK_UNKNOWN,
            chosen,
            chosenAqc,
        )
        if (family != chosen) return PairingDecision(PairingAction.ASK_SWITCH_FAMILY, family, detection.aqc)
        // Only ever switched ON: HeyCyan glasses may also be run in AQC (hotspot) mode on purpose.
        return if (family == DeviceClass.HEY_CYAN && detection.aqc && !chosenAqc) {
            PairingDecision(PairingAction.CONNECT_WITH_AQC_SWITCHED, chosen, aqc = true)
        } else {
            PairingDecision(PairingAction.CONNECT, chosen, chosenAqc)
        }
    }
}
