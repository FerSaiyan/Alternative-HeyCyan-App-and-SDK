package com.fersaiyan.cyanbridge.shared.devices

import kotlin.test.Test
import kotlin.test.assertEquals

/** Meta and MYVU names and adverts as published by their owners and in Bluetooth captures (2026-12). */
class MetaMyvuClassificationTest {
    private val metaService = "0000fd5f-0000-1000-8000-00805f9b34fb"

    /** MYVU XGA010C scan response: company 0x0BD2 data holding the name "MYVU 0F35". */
    private val myvuScanResponse = mapOf(0x0BD2 to byteArrayOf(0x13, 0x09) + "MYVU 0F35".encodeToByteArray())

    /** Scan class, and whether a bond with this name counts as Meta glasses when its service list lacks Meta's. */
    @Test
    fun names() {
        listOf(
            Triple("RB Meta 0176", DeviceClass.META_RAYBAN, true),
            Triple("RB Meta 00DM", DeviceClass.META_RAYBAN, true),
            Triple("Meta RB Display 0053", DeviceClass.META_RAYBAN, true),
            Triple("Ray-Ban Meta 1A2B", DeviceClass.META_RAYBAN, true),
            Triple("Oakley Meta 12AB", DeviceClass.META_RAYBAN, true),
            // Renamed in Meta AI: the bond check (log_mx5h9t7v) still finds them.
            Triple("Ana's Ray-Ban Meta", DeviceClass.META_RAYBAN, true),
            Triple("Meta Band 00BC", DeviceClass.UNKNOWN, false),
            Triple("Quest 3S", DeviceClass.UNKNOWN, false),
            Triple("Bray Banner", DeviceClass.UNKNOWN, false),
            Triple("MYVU DC47", DeviceClass.MEIZU_MYVU, false),
            Triple("xk one Pro", DeviceClass.TUNEBUDS, false),
            Triple(" ", DeviceClass.UNKNOWN, false),
        ).forEach { (name, expected, metaBond) ->
            assertEquals(expected, BleDeviceClassifier.guessDeviceClass(name), name)
            assertEquals(metaBond, BleDeviceClassifier.isMetaGlassesName(name), name)
        }
        assertEquals(false, BleDeviceClassifier.isMetaGlassesName(null))
    }

    @Test
    fun adverts() {
        // Nameless adverts: Meta by company 0x01AB or service 0xFD5F, but not the Neural Band (product 1537).
        assertEquals(DeviceClass.META_RAYBAN, BleDeviceClassifier.guessDeviceClass(null, listOf(metaService)))
        assertEquals(
            DeviceClass.META_RAYBAN,
            BleDeviceClassifier.guessDeviceClass(null, manufacturerData = mapOf(0x01AB to byteArrayOf(0x02, 0x01, 0x02))),
        )
        assertEquals(
            DeviceClass.UNKNOWN,
            BleDeviceClassifier.guessDeviceClass(null, manufacturerData = mapOf(0x01AB to byteArrayOf(0x01, 0x06, 0x00))),
        )
        // MYVU: company 0x0BD1, the "MYVU" scan response, or the Classic address prefix of a renamed unit.
        assertEquals(DeviceClass.MEIZU_MYVU, BleDeviceClassifier.guessDeviceClass(null, manufacturerData = mapOf(0x0BD1 to byteArrayOf(3, 0))))
        assertEquals(DeviceClass.MEIZU_MYVU, BleDeviceClassifier.guessDeviceClass(null, manufacturerData = myvuScanResponse))
        assertEquals("MYVU 0F35", BleDeviceClassifier.nameFromManufacturerData(myvuScanResponse))
        assertEquals(DeviceClass.MEIZU_MYVU, BleDeviceClassifier.guessDeviceClass("Alejandro", address = "2C:6F:4E:01:0F:35"))
        assertEquals(DeviceClass.UNKNOWN, BleDeviceClassifier.guessDeviceClass(null, manufacturerData = mapOf(0x0BD2 to byteArrayOf(1, 2))))
        // HeyCyan glasses chosen as Meta are warned about; Meta adverts chosen as HeyCyan too.
        assertEquals(
            ScanCheck(ScanCheckAction.WARN, DeviceClass.META_RAYBAN),
            PairingScanCheck.decide(DeviceClass.HEY_CYAN, PairingScanCheck.evidence("RB Meta 0176", manufacturerData = mapOf(0x01AB to byteArrayOf(2, 1, 0)))),
        )
        assertEquals(
            ScanCheck(ScanCheckAction.CONNECT),
            PairingScanCheck.decide(DeviceClass.MEIZU_MYVU, PairingScanCheck.evidence(null, manufacturerData = myvuScanResponse)),
        )
    }
}
