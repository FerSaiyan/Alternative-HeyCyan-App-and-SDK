package com.fersaiyan.cyanbridge.shared.ble

import com.fersaiyan.cyanbridge.shared.devices.BleDeviceClassifier
import com.fersaiyan.cyanbridge.shared.platform.toKotlinBytes
import platform.CoreBluetooth.CBAdvertisementDataManufacturerDataKey
import platform.CoreBluetooth.CBAdvertisementDataServiceDataKey
import platform.CoreBluetooth.CBAdvertisementDataServiceUUIDsKey
import platform.CoreBluetooth.CBUUID
import platform.Foundation.NSData

/**
 * What a CoreBluetooth advert says, in the shapes the shared classifiers take ([BleDeviceClassifier.guessDeviceClass],
 * [com.fersaiyan.cyanbridge.shared.devices.PairingScanCheck.evidence]): Android reads the same fields from its
 * ScanRecord.
 *
 * CoreBluetooth hands over a single manufacturer-specific block (`kCBAdvDataManufacturerData`): the 16-bit company
 * id, little-endian, then that company's bytes. Android's `ScanRecord.getManufacturerSpecificData()` is keyed the
 * same way, so the map here matches it for the one block iOS reports.
 */
object IosAdvertisementData {
    /** The manufacturer data of an advert keyed by company id; empty when it carries none (or less than an id). */
    fun manufacturerData(advertisementData: Map<String, Any>): Map<Int, ByteArray> {
        val raw = (advertisementData[CBAdvertisementDataManufacturerDataKey] as? NSData)?.toKotlinBytes() ?: return emptyMap()
        return manufacturerData(raw)
    }

    /** [raw] = `[company id LE16][data…]` as CoreBluetooth reports it. */
    fun manufacturerData(raw: ByteArray): Map<Int, ByteArray> {
        if (raw.size < 2) return emptyMap()
        val companyId = (raw[0].toInt() and 0xFF) or ((raw[1].toInt() and 0xFF) shl 8)
        return mapOf(companyId to raw.copyOfRange(2, raw.size))
    }

    /**
     * The service UUIDs the advert lists, as CoreBluetooth prints them ("FEA8", 128-bit strings), and the ones that
     * name a family although only their data is sent.
     */
    fun serviceUuids(advertisementData: Map<String, Any>): List<String> =
        (advertisementData[CBAdvertisementDataServiceUUIDsKey] as? List<*>)
            .orEmpty()
            .mapNotNull { (it as? CBUUID)?.UUIDString } +
            BleDeviceClassifier.familyServicesFromServiceData(
                (advertisementData[CBAdvertisementDataServiceDataKey] as? Map<*, *>)
                    ?.keys.orEmpty()
                    .mapNotNull { (it as? CBUUID)?.UUIDString },
            )
}

/** [IosAdvertisementData.manufacturerData] of this scan result. */
val BleScannedDevice.manufacturerData: Map<Int, ByteArray>
    get() = IosAdvertisementData.manufacturerData(advertisementData)

/** [IosAdvertisementData.serviceUuids] of this scan result. */
val BleScannedDevice.advertisedServiceUuids: List<String>
    get() = IosAdvertisementData.serviceUuids(advertisementData)
