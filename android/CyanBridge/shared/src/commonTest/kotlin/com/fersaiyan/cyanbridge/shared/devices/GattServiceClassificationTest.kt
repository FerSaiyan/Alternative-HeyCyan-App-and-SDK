package com.fersaiyan.cyanbridge.shared.devices

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GattServiceClassificationTest {
    private val deviceInformation = "0000180a-0000-1000-8000-00805f9b34fb"
    private val jieliRcsp = "0000ae00-0000-1000-8000-00805f9b34fb"

    @Test
    fun heyCyanServiceWins() {
        assertEquals(
            DeviceClass.HEY_CYAN,
            BleDeviceClassifier.classifyByGattServices(
                listOf(deviceInformation, jieliRcsp, "DE5BF728-D711-4E47-AF26-65E3012A5DC7"),
            ),
        )
    }

    @Test
    fun eyevueByItsServiceNotByTheSharedJieliOne() {
        assertEquals(DeviceClass.EYEVUE, BleDeviceClassifier.classifyByGattServices(listOf(jieliRcsp, "aa12")))
        assertNull(BleDeviceClassifier.classifyByGattServices(listOf(jieliRcsp, deviceInformation)))
    }

    @Test
    fun otherFamiliesByTheirServices() {
        assertEquals(DeviceClass.TUNEBUDS, BleDeviceClassifier.classifyByGattServices(listOf("fdb3")))
        assertEquals(DeviceClass.MEIZU_MYVU, BleDeviceClassifier.classifyByGattServices(listOf("00000bd1")))
        assertEquals(DeviceClass.MOYOUNG_W620, BleDeviceClassifier.classifyByGattServices(listOf("0000fea8-0000-1000-8000-00805f9b34fb")))
        assertEquals(
            DeviceClass.MEMOMIND,
            BleDeviceClassifier.classifyByGattServices(listOf("fb349b5f-8000-0080-0010-002020000000")),
        )
    }

    /** Da Echo speaks two protocols; the MoYoung SDK in the app only one. */
    @Test
    fun moyoungsJsonProtocolIsKnownButNotSupported() {
        assertNull(BleDeviceClassifier.classifyByGattServices(listOf(deviceInformation, "fa00")))
        assertTrue(BleDeviceClassifier.hasOnlyMoyoungJsonService(listOf(deviceInformation, "FA00")))
        assertFalse(BleDeviceClassifier.hasOnlyMoyoungJsonService(listOf("fea8", "fa00")))
        assertFalse(BleDeviceClassifier.hasOnlyMoyoungJsonService(listOf(deviceInformation)))
    }

    @Test
    fun moyoungAdvertDataSuggestsTheFamilyUntilTheServicesDecide() {
        listOf("FE01", "FA00").forEach { service ->
            val services = BleDeviceClassifier.familyServicesFromServiceData(listOf("180F", service))
            assertEquals(listOf(service), services)
            assertEquals(DeviceClass.MOYOUNG_W620, BleDeviceClassifier.guessDeviceClass("AI Glasses", services))
            assertEquals(DeviceClass.HEY_CYAN, BleDeviceClassifier.guessDeviceClass("M02S_CA12", services))
            val evidence = PairingScanCheck.evidence("AI Glasses", services)
            assertEquals(ScanCheck(ScanCheckAction.PROBE), PairingScanCheck.decide(DeviceClass.MOYOUNG_W620, evidence))
            assertEquals(ScanCheck(ScanCheckAction.PROBE), PairingScanCheck.decide(DeviceClass.HEY_CYAN, evidence))
        }
    }

    @Test
    fun unknownGlassesHaveNoFamily() {
        assertNull(BleDeviceClassifier.classifyByGattServices(listOf(deviceInformation, "6e40fff0-b5a3-f393-e0a9-e50e24dcca9e")))
        assertNull(BleDeviceClassifier.classifyByGattServices(emptyList()))
    }

    @Test
    fun aMissingHeyCyanServiceIsReportedOnlyWhenTheServicesAreKnown() {
        assertNull(BleDeviceClassifier.missingHeyCyanService(null))
        assertNull(BleDeviceClassifier.missingHeyCyanService(emptyList()))
        assertNull(BleDeviceClassifier.missingHeyCyanService(listOf(deviceInformation, BleDeviceClassifier.HEY_CYAN_GATT_SERVICE_UUID)))
        assertEquals(
            MissingHeyCyanService(DeviceClass.MOYOUNG_W620),
            BleDeviceClassifier.missingHeyCyanService(listOf(deviceInformation, "0000fea8-0000-1000-8000-00805f9b34fb")),
        )
        assertEquals(MissingHeyCyanService(null), BleDeviceClassifier.missingHeyCyanService(listOf(deviceInformation)))
    }
}
