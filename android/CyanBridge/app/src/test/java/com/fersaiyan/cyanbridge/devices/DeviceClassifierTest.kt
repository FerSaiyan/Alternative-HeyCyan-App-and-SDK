package com.fersaiyan.cyanbridge.devices

import android.os.ParcelUuid
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.oudmon.ble.base.scan.ScanRecord
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DeviceClassifierTest {

    @Test
    fun heyCyan_detectedByName() {
        assertEquals(DeviceClass.HEY_CYAN, DeviceClassifier.guessDeviceClass("HeyCyan-123"))
        assertEquals(DeviceClass.HEY_CYAN, DeviceClassifier.guessDeviceClass("cyan glasses"))
        assertEquals(DeviceClass.HEY_CYAN, DeviceClassifier.guessDeviceClass("O_ABC"))
        assertEquals(DeviceClass.HEY_CYAN, DeviceClassifier.guessDeviceClass("Q_001"))
    }

    @Test
    fun heyCyan_modelNamesFromFieldReports() {
        // log_mwqmez5k (set to MYVU by hand) and log_mwqq8cyw: model names without "cyan".
        assertEquals(DeviceClass.HEY_CYAN, DeviceClassifier.guessDeviceClass("M02S_CA12"))
        assertEquals(DeviceClass.HEY_CYAN, DeviceClassifier.guessDeviceClass("M02_3300"))
        assertEquals(DeviceClass.HEY_CYAN, DeviceClassifier.guessDeviceClass("A02S_1F3B"))
        assertEquals(DeviceClass.HEY_CYAN, DeviceClassifier.guessDeviceClass("CY 01_84CA"))
        assertEquals(DeviceClass.UNKNOWN, DeviceClassifier.guessDeviceClass("CY01 speaker"))
        assertEquals(DeviceClass.UNKNOWN, DeviceClassifier.guessDeviceClass("XM02S_1234"))
        assertEquals(DeviceClass.UNKNOWN, DeviceClassifier.guessDeviceClass("M023_1234"))
    }

    @Test
    fun metaRayban_detectedByName() {
        assertEquals(DeviceClass.META_RAYBAN, DeviceClassifier.guessDeviceClass("Ray-Ban Meta"))
        assertEquals(DeviceClass.META_RAYBAN, DeviceClassifier.guessDeviceClass("rayban"))
    }

    @Test
    fun meizuMyvu_detectedByName() {
        assertEquals(DeviceClass.MEIZU_MYVU, DeviceClassifier.guessDeviceClass("MYVU Star Air"))
        assertEquals(DeviceClass.MEIZU_MYVU, DeviceClassifier.guessDeviceClass("myvu_xga010c"))
    }

    @Test
    fun meizuMyvu_detectedByAdvertisedOrGattServiceWithoutName() {
        listOf(
            "00000bd3-0000-1000-8000-00805f9b34fb",
            "00000bd1-0000-1000-8000-00805f9b34fb",
        ).forEach { uuid ->
            assertEquals(
                DeviceClass.MEIZU_MYVU,
                DeviceClassifier.guessDeviceClass(null, listOf(ParcelUuid.fromString(uuid))),
            )
        }
    }

    @Test
    fun eyevue_detectedByName() {
        assertEquals(DeviceClass.EYEVUE, DeviceClassifier.guessDeviceClass("Eyevue T"))
    }

    @Test
    fun tuneBuds_detectedByNameOrManufacturer() {
        assertEquals(DeviceClass.TUNEBUDS, DeviceClassifier.guessDeviceClass("xk one Pro"))
        assertEquals(DeviceClass.TUNEBUDS, DeviceClassifier.guessDeviceClass("TuneBuds Glasses"))
        assertEquals(
            DeviceClass.TUNEBUDS,
            DeviceClassifier.guessDeviceClass(null, manufacturerCompanyIds = setOf(0x475A)),
        )
    }

    @Test
    fun moyoungW620_detectedByServiceThenNameThenReportedMacPrefix() {
        assertEquals(
            DeviceClass.MOYOUNG_W620,
            DeviceClassifier.guessDeviceClass(
                null,
                listOf(ParcelUuid.fromString("0000fea8-0000-1000-8000-00805f9b34fb")),
                manufacturerCompanyIds = setOf(0x475A),
            ),
        )
        assertEquals(DeviceClass.MOYOUNG_W620, DeviceClassifier.guessDeviceClass("W620"))
        assertEquals(DeviceClass.MOYOUNG_W620, DeviceClassifier.guessDeviceClass("MoYoung Glasses"))
        assertEquals(
            DeviceClass.MOYOUNG_W620,
            DeviceClassifier.guessDeviceClass(null, macAddress = "DB:3E:33:4C:9D:A2"),
        )
    }

    /** These glasses send data for their service without listing it. */
    @Test
    fun moyoungW620_detectedByItsServiceData() {
        val advert = intArrayOf(0x02, 0x01, 0x06, 0x09, 0x16, 0xA8, 0xFE, 0x41, 0x30, 0x33, 0x00, 0x00, 0x00)
            .map(Int::toByte).toByteArray()
        val record = ScanRecord.parseFromBytes(advert)
        assertEquals(DeviceClass.MOYOUNG_W620, DeviceClassifier.guessDeviceClass("My glasses", DeviceClassifier.advertisedServices(record)))
    }

    @Test
    fun genericAudio_detectedByName() {
        assertEquals(DeviceClass.GENERIC_AUDIO, DeviceClassifier.guessDeviceClass("AirPods Pro"))
        assertEquals(DeviceClass.GENERIC_AUDIO, DeviceClassifier.guessDeviceClass("BT Headset"))
    }

    @Test
    fun unknownWhenEmpty() {
        assertEquals(DeviceClass.UNKNOWN, DeviceClassifier.guessDeviceClass(null))
        assertEquals(DeviceClass.UNKNOWN, DeviceClassifier.guessDeviceClass(""))
        assertEquals(DeviceClass.UNKNOWN, DeviceClassifier.guessDeviceClass("   "))
    }
}
