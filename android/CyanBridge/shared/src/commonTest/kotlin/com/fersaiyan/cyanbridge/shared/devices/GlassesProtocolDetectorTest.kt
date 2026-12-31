package com.fersaiyan.cyanbridge.shared.devices

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Device-info replies of A02S, C11M10A and AQC14M08 glasses, plus one from a field report.
 */
class GlassesProtocolDetectorTest {
    private fun hex(s: String) = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private val aqc = "bc432d000683001700 0d00000000004151433134 4d30385f312e30302e30395f3236313031374151 4331344d30385f56312e30"
    private val m10aField = "bc4359008d6d0016000c001e0010004331314d3130415f322e30302e31395f323631303230433131" +
        "4d3130415f56322e30574946494331314d3130415f312e30312e30345f32363038303731383330574946494331314d3130415f56322e30"
    private val heyCyanServices = listOf("1800", "ae30", "3802", "ae3a", "1801", "6e40fff0-b5a3-f393-e0a9-e50e24dcca9e",
        "de5bf728-d711-4e47-af26-65e3012a5dc7", "180a", "fee1")

    @Test
    fun deviceInfoRequestAndReplies() {
        assertEquals("bc43020001b00000", HeyCyanDeviceInfoFrame.REQUEST.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') })
        assertEquals(HeyCyanDeviceInfoFrame.Info("AQC14M08_1.00.09_261017", "AQC14M08_V1.0", "", ""), HeyCyanDeviceInfoFrame.parse(hex(aqc)))
        assertEquals(
            HeyCyanDeviceInfoFrame.Info("C11M10A_2.00.19_261020", "C11M10A_V2.0", "WIFIC11M10A_1.01.04_2608071830", "WIFIC11M10A_V2.0"),
            HeyCyanDeviceInfoFrame.parse(hex(m10aField)),
        )
        assertNull(HeyCyanDeviceInfoFrame.parse(hex(aqc).copyOf(40)), "incomplete notify stream")
        assertNull(HeyCyanDeviceInfoFrame.parse(hex("bc7f0100ff4103")), "gate NAK of another opcode")
    }

    @Test
    fun decisions() {
        fun decide(chosen: DeviceClass, aqcChosen: Boolean, evidence: ProtocolEvidence?) =
            GlassesProtocolDetector.decide(chosen, aqcChosen, evidence?.let(GlassesProtocolDetector::detect))
        val aqcUnit = ProtocolEvidence(heyCyanServices, disFirmware = "AQC14M08_1.00.09_261017")
        val heyCyanUnit = ProtocolEvidence(heyCyanServices, deviceInfo = HeyCyanDeviceInfoFrame.parse(hex(m10aField)))

        assertEquals(PairingDecision(PairingAction.CONNECT_WITH_AQC_SWITCHED, DeviceClass.HEY_CYAN, true), decide(DeviceClass.HEY_CYAN, false, aqcUnit))
        assertEquals(PairingDecision(PairingAction.CONNECT, DeviceClass.HEY_CYAN, false), decide(DeviceClass.HEY_CYAN, false, heyCyanUnit))
        assertEquals(PairingDecision(PairingAction.CONNECT, DeviceClass.HEY_CYAN, true), decide(DeviceClass.HEY_CYAN, true, heyCyanUnit))
        assertEquals(PairingDecision(PairingAction.ASK_SWITCH_FAMILY, DeviceClass.HEY_CYAN, true), decide(DeviceClass.META_RAYBAN, false, aqcUnit))
        assertEquals(
            PairingAction.ASK_SWITCH_FAMILY,
            decide(DeviceClass.TUNEBUDS, false, ProtocolEvidence(listOf("1800", "ae00", "aa12", "180f"))).action,
        )
        // "xk one Pro" picked as MYVU: generic GATT only.
        assertEquals(PairingAction.ASK_UNKNOWN, decide(DeviceClass.MEIZU_MYVU, false, ProtocolEvidence(listOf("1800", "1801", "ff12"))).action)
        // MoYoung glasses: the protocol the app speaks, and the one it does not.
        assertEquals(PairingAction.CONNECT, decide(DeviceClass.MOYOUNG_W620, false, ProtocolEvidence(listOf("1800", "fea8"))).action)
        assertEquals(PairingAction.ASK_SWITCH_FAMILY, decide(DeviceClass.HEY_CYAN, false, ProtocolEvidence(listOf("1800", "fea8"))).action)
        assertEquals(
            PairingAction.ASK_MOYOUNG_UNSUPPORTED,
            decide(DeviceClass.MOYOUNG_W620, false, ProtocolEvidence(listOf("1800", "fa00"))).action,
        )
        assertEquals(PairingDecision(PairingAction.CONNECT_UNVERIFIED, DeviceClass.HEY_CYAN, false), decide(DeviceClass.HEY_CYAN, false, null))
    }
}
