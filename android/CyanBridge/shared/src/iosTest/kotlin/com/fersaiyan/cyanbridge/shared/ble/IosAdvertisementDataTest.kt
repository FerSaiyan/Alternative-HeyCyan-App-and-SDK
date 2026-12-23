package com.fersaiyan.cyanbridge.shared.ble

import com.fersaiyan.cyanbridge.shared.devices.BleDeviceClassifier
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.platform.toNSData
import platform.CoreBluetooth.CBAdvertisementDataManufacturerDataKey
import platform.CoreBluetooth.CBAdvertisementDataServiceDataKey
import platform.CoreBluetooth.CBAdvertisementDataServiceUUIDsKey
import platform.CoreBluetooth.CBUUID
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** CoreBluetooth adverts in the shapes the shared classifiers take (Android 2.6.0 pairing checks). */
class IosAdvertisementDataTest {
    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    /** As IosBleManager stores a scan result: CoreBluetooth's keys as strings. */
    private fun scanned(manufacturer: ByteArray?, vararg services: String) = BleScannedDevice(
        identifier = "6A3C1F22-6C4E-4A5B-9C7D-0E1F2A3B4C5D",
        name = null,
        rssi = -60,
        advertisementData = buildMap {
            manufacturer?.let { put(CBAdvertisementDataManufacturerDataKey.toString(), it.toNSData()) }
            if (services.isNotEmpty()) put(CBAdvertisementDataServiceUUIDsKey.toString(), services.map { CBUUID.UUIDWithString(it) })
        },
    )

    @Test
    fun theCompanyIdIsTheFirstTwoBytesLittleEndian() {
        val data = IosAdvertisementData.manufacturerData(bytes(0xAB, 0x01, 0x01, 0x06, 0x7F))
        assertEquals(setOf(0x01AB), data.keys)
        assertContentEquals(bytes(0x01, 0x06, 0x7F), data.getValue(0x01AB))
        assertContentEquals(ByteArray(0), IosAdvertisementData.manufacturerData(bytes(0x4C, 0x00)).getValue(0x004C))
        assertTrue(IosAdvertisementData.manufacturerData(bytes(0xAB)).isEmpty(), "shorter than a company id")
    }

    @Test
    fun aScanResultExposesItsManufacturerDataAndServices() {
        val device = scanned(bytes(0xAB, 0x01, 0x02, 0x00), "FD5F")
        assertContentEquals(bytes(0x02, 0x00), device.manufacturerData.getValue(0x01AB))
        assertEquals(listOf("FD5F"), device.advertisedServiceUuids)

        val bare = scanned(null)
        assertTrue(bare.manufacturerData.isEmpty())
        assertTrue(bare.advertisedServiceUuids.isEmpty())
    }

    @Test
    fun moYoungGlassesAreFoundByTheirServiceData() {
        val device = BleScannedDevice(
            identifier = "6A3C1F22-6C4E-4A5B-9C7D-0E1F2A3B4C5D",
            name = "My glasses",
            rssi = -60,
            advertisementData = mapOf(
                CBAdvertisementDataServiceDataKey.toString() to mapOf<Any?, Any?>(
                    CBUUID.UUIDWithString("FEA8") to bytes(0x41, 0x30, 0x33).toNSData(),
                    CBUUID.UUIDWithString("FE9F") to bytes(0x00).toNSData(),
                ),
            ),
        )
        assertEquals(listOf("FEA8"), device.advertisedServiceUuids)
    }

    @Test
    fun theDataBytesLetTheClassifierTellMetaGlassesFromTheNeuralBand() {
        val glasses = scanned(bytes(0xAB, 0x01, 0x02, 0x00, 0x00))
        val band = scanned(bytes(0xAB, 0x01, 0x01, 0x06, 0x00)) // product 1537

        assertEquals(
            DeviceClass.META_RAYBAN,
            BleDeviceClassifier.guessDeviceClass(advertisedName = null, manufacturerData = glasses.manufacturerData),
        )
        assertEquals(
            DeviceClass.UNKNOWN,
            BleDeviceClassifier.guessDeviceClass(advertisedName = null, manufacturerData = band.manufacturerData),
        )
    }
}
